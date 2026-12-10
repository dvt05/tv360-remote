package com.tv360.bridge.atvremote

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import kotlin.math.min

enum class PairingState {
    UNPAIRED,
    AWAITING_CODE,
    PAIRED,
    UNAVAILABLE
}

/**
 * Pure-JVM implementation of Android TV Remote Protocol v2:
 * - Port 6467: Polo pairing over TLS with 6-hex challenge/response (`startPairing` / `finishPairing`).
 * - Port 6466: Persistent mutual-TLS control session (`RemoteConfigure`, `RemoteSetActive`,
 *   `RemotePingRequest`/`Response`, `RemoteStart`, `RemoteSetVolumeLevel`, `RemoteKeyInject`,
 *   and `RemoteAppLinkLaunchRequest`), auto-probing `127.0.0.1` then local non-loopback IPv4s.
 */
class AndroidTvRemoteClient(
    private val certStore: TvCertStore,
    private val onStateChanged: (connected: Boolean, pairingState: PairingState, detail: String) -> Unit,
    private val onTvPowerChanged: (Boolean) -> Unit,
    private val onVolumeChanged: (level: Int, max: Int, muted: Boolean) -> Unit,
    private val pairingPort: Int = PAIRING_PORT,
    private val remotePort: Int = REMOTE_PORT,
    private val postPairingConnectDelayMs: Long = POST_PAIRING_CONNECT_DELAY_MS,
    private val handshakeDropRetryMs: Long = HANDSHAKE_DROP_RETRY_MS,
    private val candidateHostsProvider: (String?) -> List<String> = Companion::discoverCandidateHosts
) {

    private data class PairingSession(
        val socket: SSLSocket,
        val input: InputStream,
        val output: OutputStream,
        val clientCert: X509Certificate,
        val serverCert: X509Certificate,
        val host: String,
        val pairingSeq: Long
    )

    private data class RemoteSession(
        val socket: SSLSocket,
        val input: InputStream,
        val output: OutputStream,
        val host: String,
        @Volatile var closedLocally: Boolean = false
    )

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "atv-remote-sched").apply { isDaemon = true }
    }
    private val remoteExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "atv-remote-io").apply { isDaemon = true }
    }

    private val writeLock = Any()
    private val pairingLock = Any()
    private val pairingControlLock = Any()
    private val reconnectLock = Any()

    private val shuttingDown = AtomicBoolean(false)
    private val pairingInProgress = AtomicBoolean(false)
    private val pairingAttemptSeq = AtomicLong(0L)
    private val remoteAttemptSeq = AtomicLong(0L)
    private val connectedFlag = AtomicBoolean(false)
    private val stateRef = AtomicReference(
        if (certStore.isPaired) PairingState.PAIRED else PairingState.UNPAIRED
    )

    private val pairingSockets = SocketSlot()
    private val remoteSockets = SocketSlot()

    @Volatile
    private var activePairing: PairingSession? = null

    @Volatile
    private var activeRemote: RemoteSession? = null

    @Volatile
    private var lastGoodHost: String? = null

    @Volatile
    private var backoffMs: Long = INITIAL_BACKOFF_MS

    @Volatile
    private var handshakeDropCount: Int = 0

    private var reconnectFuture: ScheduledFuture<*>? = null

    val isConnected: Boolean
        get() = connectedFlag.get()

    val pairingState: PairingState
        get() = stateRef.get()

    internal val isPairingInProgress: Boolean
        get() = pairingInProgress.get()

    /**
     * Starts background lifecycle: connects to remote port 6466 if already paired,
     * or probes local pairing port 6467 availability if unpaired.
     */
    fun start() {
        shuttingDown.set(false)
        backoffMs = INITIAL_BACKOFF_MS
        handshakeDropCount = 0
        if (certStore.isPaired) {
            updateState(false, PairingState.PAIRED, "Đang kết nối Remote v2...")
            scheduleReconnect(0L)
        } else {
            updateState(false, PairingState.UNPAIRED, "Đang kiểm tra dịch vụ Remote v2...")
            remoteExecutor.execute { probeAvailabilityWhenUnpaired() }
        }
    }

    /**
     * Triggers an immediate reconnect or availability re-probe (e.g. when network returns).
     */
    fun triggerReconnectNow() {
        if (shuttingDown.get()) return
        if (stateRef.get() == PairingState.AWAITING_CODE || pairingInProgress.get() || activePairing != null) return

        if (certStore.isPaired) {
            if (connectedFlag.get()) return
            backoffMs = INITIAL_BACKOFF_MS
            handshakeDropCount = 0
            scheduleReconnect(0L)
        } else {
            remoteExecutor.execute { probeAvailabilityWhenUnpaired() }
        }
    }

    /**
     * Initiates Polo pairing on port 6467 until TV displays the 6-character hex code.
     */
    fun startPairing(): Result<String> {
        val mySeq = synchronized(pairingControlLock) {
            if (shuttingDown.get()) {
                return Result.failure(IllegalStateException("Remote client đã dừng"))
            }
            val seq = pairingAttemptSeq.incrementAndGet()
            pairingInProgress.set(true)
            seq
        }
        closePairingSocketsIfCurrent(mySeq)

        synchronized(pairingLock) {
            if (shuttingDown.get() || pairingAttemptSeq.get() != mySeq) {
                clearPairingInProgressIfCurrent(mySeq)
                return Result.failure(IOException("Phiên ghép đôi đã bị hủy hoặc thay thế"))
            }
            cancelScheduledReconnect()
            closePairingSocketsIfCurrent(mySeq)
            closeRemoteSession()

            return try {
                val (_, clientCert) = certStore.ensureKeyAndCert()

                val (socket, host) = connectTlsWithProbe(
                    sslContextFactory = { trace -> certStore.createSslContext(trace) },
                    port = pairingPort,
                    readTimeoutMs = PAIRING_READ_TIMEOUT_MS,
                    preferredHost = lastGoodHost,
                    slot = pairingSockets,
                    isAborted = { isPairingAborted(mySeq) }
                )

                val serverCert = socket.session.peerCertificates.firstOrNull() as? X509Certificate
                    ?: throw IOException("TV không cung cấp chứng chỉ X.509")

                val input = socket.inputStream
                val output = socket.outputStream

                // Step 1: PairingRequest -> PairingRequestAck
                ProtoWire.writeFramed(output, ProtoWire.encodePairingRequest("atvremote", "TV360 Bridge"))
                val ack = readPoloFrame(input)
                if (ack.status != POLO_STATUS_OK || ack.payloadType != PoloPayloadType.PAIRING_REQUEST_ACK) {
                    throw IOException("TV từ chối PairingRequest (status=${ack.status})")
                }

                // Step 2: Options (HEX 6, INPUT) -> Options
                ProtoWire.writeFramed(output, ProtoWire.encodePairingOptionsHex6())
                val opts = readPoloFrame(input)
                if (opts.status != POLO_STATUS_OK || opts.payloadType != PoloPayloadType.OPTIONS) {
                    throw IOException("TV từ chối Options (status=${opts.status})")
                }

                // Step 3: Configuration (HEX 6, INPUT) -> ConfigurationAck
                ProtoWire.writeFramed(output, ProtoWire.encodePairingConfigHex6())
                val cfgAck = readPoloFrame(input)
                if (cfgAck.status != POLO_STATUS_OK || cfgAck.payloadType != PoloPayloadType.CONFIGURATION_ACK) {
                    throw IOException("TV từ chối Configuration (status=${cfgAck.status})")
                }

                val session = PairingSession(socket, input, output, clientCert, serverCert, host, mySeq)
                val promoted = pairingSockets.promoteToActive(socket, isAborted = { isPairingAborted(mySeq) }) {
                    activePairing = session
                }
                if (!promoted) {
                    closeQuietly(socket)
                    clearPairingInProgressIfCurrent(mySeq)
                    return Result.failure(IOException("Phiên ghép đôi đã bị hủy"))
                }
                if (isPairingAborted(mySeq)) {
                    closePairingSocketsIfCurrent(mySeq)
                    clearPairingInProgressIfCurrent(mySeq)
                    return Result.failure(IOException("Phiên ghép đôi đã bị hủy hoặc thay thế"))
                }

                lastGoodHost = host
                val serverLabel = ack.serverName.ifBlank { host }
                val negotiatedProto = socket.session.protocol ?: "TLS"
                updateState(false, PairingState.AWAITING_CODE, "TV ($serverLabel, $negotiatedProto) đang hiện mã 6 ký tự")
                Result.success("TV ($serverLabel) đang hiển thị mã ghép 6 ký tự")
            } catch (e: Throwable) {
                closePairingSocketsIfCurrent(mySeq)
                val isCurrentAttempt = clearPairingInProgressIfCurrent(mySeq)
                if (!shuttingDown.get() && isCurrentAttempt && !isPairingAborted(mySeq)) {
                    val nextState = when {
                        certStore.isPaired -> PairingState.PAIRED
                        e is ConnectAttemptFailedException -> PairingState.UNAVAILABLE
                        else -> PairingState.UNPAIRED
                    }
                    updateState(false, nextState, "Không bắt đầu được ghép đôi: ${e.message}")
                    if (certStore.isPaired) {
                        scheduleReconnect(0L)
                    }
                }
                Result.failure(e)
            }
        }
    }

    /**
     * Completes Polo pairing using the 6-character hex code shown on TV, marks paired,
     * and connects to control port 6466.
     */
    fun finishPairing(hexCode: String): Result<String> {
        val cleanHex = hexCode.trim().uppercase(Locale.US)
        synchronized(pairingLock) {
            val session = activePairing
            if (session == null || session.socket.isClosed || stateRef.get() != PairingState.AWAITING_CODE) {
                return Result.failure(IllegalStateException("Chưa có phiên ghép đôi đang chờ mã"))
            }
            val mySeq = session.pairingSeq
            if (isPairingAborted(mySeq)) {
                clearPairingInProgressIfCurrent(mySeq)
                closePairingSocketsIfCurrent(mySeq)
                return Result.failure(IOException("Phiên ghép đôi đã bị hủy hoặc thay thế"))
            }

            val secretResult = TvCertStore.computePairingSecret(
                clientCert = session.clientCert,
                serverCert = session.serverCert,
                hexPin6 = cleanHex
            )
            if (secretResult.isFailure) {
                return Result.failure(secretResult.exceptionOrNull()!!)
            }

            return try {
                ProtoWire.writeFramed(session.output, ProtoWire.encodePairingSecret(secretResult.getOrThrow()))
                val resp = readPoloFrame(session.input)
                if (resp.status == POLO_STATUS_BAD_SECRET) {
                    throw IOException("Mã ghép đôi không đúng (STATUS_BAD_SECRET=402)")
                }
                if (resp.status != POLO_STATUS_OK || resp.payloadType != PoloPayloadType.SECRET_ACK) {
                    throw IOException("TV từ chối xác nhận mã ghép (status=${resp.status})")
                }

                closePairingSocketsIfCurrent(mySeq)
                val finalized = synchronized(pairingControlLock) {
                    if (shuttingDown.get() || pairingAttemptSeq.get() != mySeq) {
                        false
                    } else {
                        pairingInProgress.set(false)
                        true
                    }
                }
                if (!finalized) {
                    return Result.failure(IllegalStateException("Phiên ghép đôi đã bị hủy hoặc thay thế"))
                }

                lastGoodHost = session.host
                certStore.isPaired = true
                backoffMs = INITIAL_BACKOFF_MS
                handshakeDropCount = 0
                if (!isPairingAborted(mySeq)) {
                    updateState(false, PairingState.PAIRED, "Đã ghép đôi — đang kết nối Remote v2...")
                    scheduleReconnect(postPairingConnectDelayMs)
                }
                Result.success("Ghép đôi Android TV Remote v2 thành công")
            } catch (e: Throwable) {
                closePairingSocketsIfCurrent(mySeq)
                val isCurrentAttempt = clearPairingInProgressIfCurrent(mySeq)
                if (!shuttingDown.get() && isCurrentAttempt && !isPairingAborted(mySeq)) {
                    val fallbackState = if (certStore.isPaired) PairingState.PAIRED else PairingState.UNPAIRED
                    updateState(false, fallbackState, "Ghép đôi thất bại: ${e.message}")
                    if (certStore.isPaired) {
                        scheduleReconnect(0L)
                    }
                }
                Result.failure(e)
            }
        }
    }

    /**
     * Cancels any active pairing session immediately without blocking on socket reads.
     */
    fun cancelPairing() {
        val cancelSeq = synchronized(pairingControlLock) {
            val seq = pairingAttemptSeq.incrementAndGet()
            pairingInProgress.set(false)
            seq
        }
        closePairingSocketsIfCurrent(cancelSeq)
        synchronized(pairingLock) {
            if (pairingAttemptSeq.get() != cancelSeq) return
            closePairingSocketsIfCurrent(cancelSeq)
        }
        if (shuttingDown.get() || pairingAttemptSeq.get() != cancelSeq) return
        if (certStore.isPaired) {
            updateState(connectedFlag.get(), PairingState.PAIRED, "Đã hủy phiên ghép mới")
            scheduleReconnect(0L)
        } else {
            updateState(false, PairingState.UNPAIRED, "Đã hủy ghép đôi")
        }
    }

    /**
     * Sends a single SHORT key press (`KEY_DIRECTION_SHORT = 3`) over the active Remote v2 TLS session.
     */
    fun sendKey(keycode: Int): Result<Unit> {
        if (keycode <= 0) {
            return Result.failure(IllegalArgumentException("Keycode không hợp lệ: $keycode"))
        }
        if (!connectedFlag.get()) {
            return Result.failure(IllegalStateException("Remote v2 chưa kết nối"))
        }
        return sendRemotePayload(ProtoWire.encodeRemoteKeyInject(keycode, KEY_DIRECTION_SHORT))
    }

    /**
     * Sends a `RemoteAppLinkLaunchRequest` (deep link / URL) over the active Remote v2 TLS session.
     */
    fun launchAppLink(url: String): Result<Unit> {
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty()) {
            return Result.failure(IllegalArgumentException("URL không được rỗng"))
        }
        if (!connectedFlag.get()) {
            return Result.failure(IllegalStateException("Remote v2 chưa kết nối"))
        }
        return sendRemotePayload(ProtoWire.encodeRemoteAppLink(cleanUrl))
    }

    /**
     * Permanently closes sockets and shuts down background scheduler/reader executors.
     */
    fun shutdown() {
        synchronized(pairingControlLock) {
            shuttingDown.set(true)
            pairingAttemptSeq.incrementAndGet()
            pairingInProgress.set(false)
        }
        cancelScheduledReconnect()
        closeAllPairingSockets()
        closeRemoteSession()
        connectedFlag.set(false)
        scheduler.shutdownNow()
        remoteExecutor.shutdownNow()
    }

    private fun probeAvailabilityWhenUnpaired() {
        if (shuttingDown.get() || certStore.isPaired || pairingInProgress.get() || activePairing != null) return
        val reachable = candidateHostsProvider(lastGoodHost).any { host ->
            val probe = Socket()
            try {
                probe.connect(InetSocketAddress(host, pairingPort), CONNECT_TIMEOUT_MS)
                lastGoodHost = host
                true
            } catch (_: IOException) {
                false
            } finally {
                closeQuietly(probe)
            }
        }
        if (shuttingDown.get() || certStore.isPaired || pairingInProgress.get() || activePairing != null) return
        if (reachable) {
            updateState(false, PairingState.UNPAIRED, "Sẵn sàng ghép Remote v2 (cổng $pairingPort)")
        } else {
            updateState(false, PairingState.UNAVAILABLE, "Chưa thấy dịch vụ Android TV Remote (cổng $pairingPort)")
        }
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (shuttingDown.get() || !certStore.isPaired || pairingInProgress.get() || activePairing != null) return
        synchronized(reconnectLock) {
            reconnectFuture?.cancel(false)
            reconnectFuture = scheduler.schedule({
                if (!shuttingDown.get() && certStore.isPaired && !pairingInProgress.get() && activePairing == null) {
                    remoteExecutor.execute { runRemoteSession() }
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun cancelScheduledReconnect() {
        synchronized(reconnectLock) {
            reconnectFuture?.cancel(false)
            reconnectFuture = null
        }
    }

    private fun runRemoteSession() {
        if (shuttingDown.get() || !certStore.isPaired || pairingInProgress.get() || activePairing != null) return
        if (activeRemote?.socket?.isClosed == false) return

        val myRemoteSeq = remoteAttemptSeq.get()
        var session: RemoteSession? = null
        var receivedAnyValidFrame = false
        var quickRetryMs: Long? = null
        var shouldReschedule = true
        try {
            val (socket, host) = connectTlsWithProbe(
                sslContextFactory = { trace -> certStore.createSslContext(trace) },
                port = remotePort,
                readTimeoutMs = PAIRING_READ_TIMEOUT_MS,
                preferredHost = lastGoodHost,
                slot = remoteSockets,
                isAborted = { isRemoteAborted(myRemoteSeq) }
            )
            // Keep read infinite once TLS handshake completes; server pings keep the session alive.
            socket.soTimeout = 0
            val negotiatedProto = socket.session.protocol ?: "TLS"
            val newSession = RemoteSession(socket, socket.inputStream, socket.outputStream, host)
            val promoted = remoteSockets.promoteToActive(
                socket,
                isAborted = { isRemoteAborted(myRemoteSeq) || !certStore.isPaired }
            ) {
                activeRemote = newSession
            }
            if (!promoted) {
                closeQuietly(socket)
                shouldReschedule = false
                return
            }
            session = newSession
            lastGoodHost = host

            var sessionReady = false
            var negotiatedFeatures = REQUESTED_FEATURES

            while (!shuttingDown.get() && !socket.isClosed) {
                val frame = ProtoWire.readFramed(session.input) ?: break
                receivedAnyValidFrame = true
                handshakeDropCount = 0
                when (val event = ProtoWire.decodeRemoteMessage(frame)) {
                    is TvRemoteEvent.RemoteConfigure -> {
                        val masked = event.code1 and REQUESTED_FEATURES
                        negotiatedFeatures = if (masked != 0) masked else REQUESTED_FEATURES
                        val reply = ProtoWire.encodeRemoteConfigure(
                            code1 = negotiatedFeatures,
                            packageName = "atvremote",
                            appVersion = "1.0.0"
                        )
                        if (sendSessionFrame(session, reply).isFailure) break
                    }

                    is TvRemoteEvent.RemoteSetActive -> {
                        val reply = ProtoWire.encodeRemoteSetActive(negotiatedFeatures)
                        if (sendSessionFrame(session, reply).isFailure) break
                        sessionReady = ensureSessionReady(sessionReady, host, negotiatedProto)
                    }

                    is TvRemoteEvent.RemotePingRequest -> {
                        val pong = ProtoWire.encodeRemotePingResponse(event.val1)
                        if (sendSessionFrame(session, pong).isFailure) break
                        sessionReady = ensureSessionReady(sessionReady, host, negotiatedProto)
                    }

                    is TvRemoteEvent.RemoteStart -> {
                        sessionReady = ensureSessionReady(sessionReady, host, negotiatedProto)
                        onTvPowerChanged(event.started)
                    }

                    is TvRemoteEvent.RemoteSetVolumeLevel -> {
                        onVolumeChanged(event.volumeLevel, event.volumeMax, event.volumeMuted)
                    }

                    is TvRemoteEvent.RemoteError -> {
                        if (event.value) {
                            updateState(
                                connectedFlag.get(),
                                PairingState.PAIRED,
                                "Remote v2 nhận thông báo lỗi từ TV"
                            )
                        }
                    }

                    is TvRemoteEvent.RemotePingResponse,
                    is TvRemoteEvent.RemoteKeyInject,
                    is TvRemoteEvent.RemoteAppLinkLaunchRequest,
                    is TvRemoteEvent.Unknown -> Unit
                }
            }
        } catch (sslEx: SSLException) {
            val locallyCancelled = (session?.closedLocally == true) || isRemoteAborted(myRemoteSeq)
            if (!locallyCancelled) {
                if (sslEx is SSLHandshakeException || !receivedAnyValidFrame) {
                    val reason = "${sslEx.javaClass.simpleName}: ${sslEx.message ?: "TLS handshake error"}"
                    val outcome = handleHandshakeRejection(reason)
                    quickRetryMs = outcome.first
                    shouldReschedule = outcome.second
                } else {
                    updateState(false, PairingState.PAIRED, "Mất phiên TLS Remote v2: ${sslEx.message}")
                }
            } else {
                shouldReschedule = false
            }
        } catch (dropEx: TlsHandshakeDropException) {
            val locallyCancelled = (session?.closedLocally == true) || isRemoteAborted(myRemoteSeq)
            if (!locallyCancelled) {
                val rootCause = dropEx.cause
                val baseReason = "${rootCause?.javaClass?.simpleName ?: "IOException"}: ${rootCause?.message ?: "TLS socket closed"}"
                val reason = if (dropEx.diagnostic.isNotBlank()) "$baseReason [${dropEx.diagnostic}]" else baseReason
                val outcome = handleHandshakeRejection(reason)
                quickRetryMs = outcome.first
                shouldReschedule = outcome.second
            } else {
                shouldReschedule = false
            }
        } catch (e: ConnectAttemptFailedException) {
            if (!isRemoteAborted(myRemoteSeq) && certStore.isPaired) {
                handshakeDropCount = 0
                updateState(false, PairingState.PAIRED, "Chờ cổng Remote v2 ($remotePort): ${e.message}")
            } else {
                shouldReschedule = false
            }
        } catch (e: IOException) {
            val locallyCancelled = (session?.closedLocally == true) || isRemoteAborted(myRemoteSeq)
            if (!locallyCancelled && certStore.isPaired) {
                updateState(false, PairingState.PAIRED, "Ngắt kết nối Remote v2: ${e.message}")
            } else {
                shouldReschedule = false
            }
        } catch (e: Throwable) {
            if (!isRemoteAborted(myRemoteSeq) && certStore.isPaired) {
                updateState(false, PairingState.PAIRED, "Lỗi Remote v2: ${e.message}")
            } else {
                shouldReschedule = false
            }
        } finally {
            closeRemoteSessionIfMatches(session)
            if (remoteAttemptSeq.get() == myRemoteSeq) {
                connectedFlag.set(false)
            }
            if (shouldReschedule && !isRemoteAborted(myRemoteSeq) && certStore.isPaired) {
                val delay = quickRetryMs ?: backoffMs.also {
                    backoffMs = min(backoffMs * 2, MAX_BACKOFF_MS)
                }
                scheduleReconnect(delay)
            }
        }
    }

    /**
     * Requires [MAX_HANDSHAKE_DROPS_BEFORE_UNPAIR] consecutive handshake failures before clearing `isPaired`,
     * protecting remote boxes from transient Conscrypt socket/TLS errors during post-pairing truststore
     * reload or TV service startup.
     * Returns `(quickRetryDelayMs, shouldReschedule)`.
     */
    private fun handleHandshakeRejection(reason: String): Pair<Long?, Boolean> {
        handshakeDropCount += 1
        if (handshakeDropCount >= MAX_HANDSHAKE_DROPS_BEFORE_UNPAIR) {
            certStore.isPaired = false
            connectedFlag.set(false)
            handshakeDropCount = 0
            updateState(
                false,
                PairingState.UNPAIRED,
                "TV đã từ chối chứng chỉ ($reason) — cần ghép đôi lại"
            )
            return null to false
        }
        updateState(
            false,
            PairingState.PAIRED,
            "Đang xác minh lại chứng chỉ TLS Remote v2 ($handshakeDropCount/$MAX_HANDSHAKE_DROPS_BEFORE_UNPAIR)..."
        )
        return handshakeDropRetryMs to true
    }

    private fun sendRemotePayload(payload: ByteArray): Result<Unit> {
        val session = activeRemote
            ?: return Result.failure(IllegalStateException("Remote v2 chưa kết nối"))
        val result = sendSessionFrame(session, payload)
        if (result.isFailure && !shuttingDown.get() && certStore.isPaired && !pairingInProgress.get() && activePairing == null) {
            updateState(false, PairingState.PAIRED, "Mất kết nối Remote v2 khi gửi lệnh")
            scheduleReconnect(backoffMs)
        }
        return result
    }

    private fun sendSessionFrame(session: RemoteSession, payload: ByteArray): Result<Unit> {
        return synchronized(writeLock) {
            val current = activeRemote
            if (current == null || current !== session || current.socket.isClosed) {
                return@synchronized Result.failure(IllegalStateException("Remote v2 đã đóng kết nối"))
            }
            try {
                ProtoWire.writeFramed(current.output, payload)
                Result.success(Unit)
            } catch (e: IOException) {
                closeRemoteSessionIfMatches(current)
                connectedFlag.set(false)
                Result.failure(e)
            }
        }
    }

    /**
     * Connects to [port] over TLS across candidate hosts (RFC1918 LAN IPv4 first, then `127.0.0.1`).
     * For each TCP-reachable host, attempts OS-default TLS first and falls back to strict `TLSv1.2`
     * on handshake drop; if a host still rejects TLS, continues probing remaining hosts before failing
     * with a compact 1-line TLS diagnostic trace.
     */
    private fun connectTlsWithProbe(
        sslContextFactory: (TlsHandshakeTrace) -> SSLContext,
        port: Int,
        readTimeoutMs: Int,
        preferredHost: String?,
        slot: SocketSlot,
        isAborted: () -> Boolean
    ): Pair<SSLSocket, String> {
        val hosts = candidateHostsProvider(preferredHost)
        var lastConnectError: IOException? = null
        var lastHandshakeError: Throwable? = null
        val diagEntries = ArrayList<String>(hosts.size)

        for (host in hosts) {
            if (isAborted()) throw IOException("Đã hủy kết nối")

            val defaultTrace = TlsHandshakeTrace()
            val defaultOutcome = attemptSingleTlsHandshake(
                sslContext = sslContextFactory(defaultTrace),
                host = host,
                port = port,
                readTimeoutMs = readTimeoutMs,
                forceTls12Only = false,
                slot = slot,
                isAborted = isAborted
            )
            when (defaultOutcome) {
                is HandshakeAttempt.Success -> return defaultOutcome.socket to host
                is HandshakeAttempt.TcpConnectFailed -> {
                    lastConnectError = defaultOutcome.error
                    continue
                }
                is HandshakeAttempt.Aborted -> throw defaultOutcome.error
                is HandshakeAttempt.Timeout -> throw defaultOutcome.error
                is HandshakeAttempt.TlsFailed -> {
                    var hostDiag = "$host(def:${defaultTrace.toShortString()}"
                    var hostError: Throwable = defaultOutcome.error

                    if (defaultOutcome.canRetryTls12 && !isAborted()) {
                        val tls12Trace = TlsHandshakeTrace()
                        val tls12Outcome = attemptSingleTlsHandshake(
                            sslContext = sslContextFactory(tls12Trace),
                            host = host,
                            port = port,
                            readTimeoutMs = readTimeoutMs,
                            forceTls12Only = true,
                            slot = slot,
                            isAborted = isAborted
                        )
                        when (tls12Outcome) {
                            is HandshakeAttempt.Success -> return tls12Outcome.socket to host
                            is HandshakeAttempt.Aborted -> throw tls12Outcome.error
                            is HandshakeAttempt.Timeout -> throw tls12Outcome.error
                            is HandshakeAttempt.TcpConnectFailed -> {
                                hostDiag += ";1.2:tcp-err"
                            }
                            is HandshakeAttempt.TlsFailed -> {
                                hostDiag += ";1.2:${tls12Trace.toShortString()}"
                                hostError = tls12Outcome.error
                            }
                        }
                    }
                    diagEntries += "$hostDiag)"
                    lastHandshakeError = hostError
                }
            }
        }

        if (lastHandshakeError != null) {
            val diag = diagEntries.joinToString(" | ")
            throw TlsHandshakeDropException(lastHandshakeError, diag)
        }

        throw ConnectAttemptFailedException(
            "Không kết nối được cổng $port trên ${hosts.joinToString(", ")}",
            lastConnectError
        )
    }

    private sealed class HandshakeAttempt {
        data class Success(val socket: SSLSocket) : HandshakeAttempt()
        data class TcpConnectFailed(val error: IOException) : HandshakeAttempt()
        data class Aborted(val error: IOException) : HandshakeAttempt()
        data class Timeout(val error: SocketTimeoutException) : HandshakeAttempt()
        data class TlsFailed(val error: Throwable, val canRetryTls12: Boolean) : HandshakeAttempt()
    }

    private fun attemptSingleTlsHandshake(
        sslContext: SSLContext,
        host: String,
        port: Int,
        readTimeoutMs: Int,
        forceTls12Only: Boolean,
        slot: SocketSlot,
        isAborted: () -> Boolean
    ): HandshakeAttempt {
        val rawSocket = Socket()
        if (!slot.publishConnectSocket(rawSocket, isAborted)) {
            closeQuietly(rawSocket)
            return HandshakeAttempt.Aborted(IOException("Đã hủy kết nối"))
        }
        try {
            rawSocket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        } catch (io: IOException) {
            slot.clearConnectSocket(rawSocket)
            closeQuietly(rawSocket)
            return if (isAborted()) {
                HandshakeAttempt.Aborted(IOException("Đã hủy kết nối"))
            } else {
                HandshakeAttempt.TcpConnectFailed(io)
            }
        }

        val sslSocket = (sslContext.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket).apply {
            useClientMode = true
            soTimeout = readTimeoutMs
            if (forceTls12Only && supportedProtocols.contains("TLSv1.2")) {
                enabledProtocols = arrayOf("TLSv1.2")
            }
        }
        val canRetryTls12 = !forceTls12Only &&
            sslSocket.supportedProtocols.contains("TLSv1.2") &&
            sslSocket.enabledProtocols.any { it != "TLSv1.2" }

        if (!slot.promoteToTls(rawSocket, sslSocket, isAborted)) {
            slot.clearConnectSocket(rawSocket)
            closeQuietly(sslSocket)
            return HandshakeAttempt.Aborted(IOException("Đã hủy kết nối"))
        }
        return try {
            sslSocket.startHandshake()
            HandshakeAttempt.Success(sslSocket)
        } catch (timeoutEx: SocketTimeoutException) {
            slot.clearTlsSocket(sslSocket)
            closeQuietly(sslSocket)
            if (isAborted()) HandshakeAttempt.Aborted(IOException("Đã hủy kết nối")) else HandshakeAttempt.Timeout(timeoutEx)
        } catch (sslEx: SSLException) {
            slot.clearTlsSocket(sslSocket)
            closeQuietly(sslSocket)
            if (isAborted()) HandshakeAttempt.Aborted(IOException("Đã hủy kết nối")) else HandshakeAttempt.TlsFailed(sslEx, canRetryTls12)
        } catch (ioEx: IOException) {
            slot.clearTlsSocket(sslSocket)
            closeQuietly(sslSocket)
            if (isAborted()) HandshakeAttempt.Aborted(IOException("Đã hủy kết nối")) else HandshakeAttempt.TlsFailed(ioEx, canRetryTls12)
        } catch (t: Throwable) {
            slot.clearTlsSocket(sslSocket)
            closeQuietly(sslSocket)
            throw t
        }
    }

    private fun isPairingAborted(expectedPairingSeq: Long): Boolean =
        shuttingDown.get() || pairingAttemptSeq.get() != expectedPairingSeq

    private fun clearPairingInProgressIfCurrent(expectedSeq: Long): Boolean =
        synchronized(pairingControlLock) {
            if (pairingAttemptSeq.get() == expectedSeq) {
                pairingInProgress.set(false)
                true
            } else {
                false
            }
        }

    private fun isRemoteAborted(expectedRemoteSeq: Long): Boolean =
        shuttingDown.get() || pairingInProgress.get() || activePairing != null || remoteAttemptSeq.get() != expectedRemoteSeq

    private fun closePairingSocketsIfCurrent(expectedSeq: Long) {
        pairingSockets.drainAll(shouldDrain = { pairingAttemptSeq.get() == expectedSeq }) {
            activePairing = null
        }.forEach(::closeQuietly)
    }

    private fun closeAllPairingSockets() {
        pairingSockets.drainAll {
            activePairing = null
        }.forEach(::closeQuietly)
    }

    private fun readPoloFrame(input: InputStream): PoloOuter {
        val bytes = ProtoWire.readFramed(input)
            ?: throw EOFException("TV đã đóng luồng ghép nối")
        return ProtoWire.decodeOuterMessage(bytes)
    }

    private fun closeRemoteSession() {
        remoteAttemptSeq.incrementAndGet()
        remoteSockets.drainAll {
            activeRemote?.closedLocally = true
            activeRemote = null
        }.forEach(::closeQuietly)
    }

    private fun closeRemoteSessionIfMatches(session: RemoteSession?) {
        if (session == null) return
        session.closedLocally = true
        remoteSockets.clearActive(session.socket) {
            if (activeRemote === session) {
                activeRemote = null
            }
        }
        closeQuietly(session.socket)
    }

    private class SocketSlot {
        private val lock = Any()
        private var connectSocket: Socket? = null
        private var tlsSocket: SSLSocket? = null
        private var activeSocket: Socket? = null

        fun publishConnectSocket(socket: Socket, isAborted: () -> Boolean): Boolean = synchronized(lock) {
            if (isAborted()) return false
            connectSocket = socket
            true
        }

        fun clearConnectSocket(socket: Socket) = synchronized(lock) {
            if (connectSocket === socket) {
                connectSocket = null
            }
        }

        fun promoteToTls(rawSocket: Socket, sslSocket: SSLSocket, isAborted: () -> Boolean): Boolean = synchronized(lock) {
            if (isAborted()) return false
            // Publish tlsSocket before clearing connectSocket so drainAll() never misses the transition.
            tlsSocket = sslSocket
            if (connectSocket === rawSocket) {
                connectSocket = null
            }
            true
        }

        fun clearTlsSocket(sslSocket: SSLSocket) = synchronized(lock) {
            if (tlsSocket === sslSocket) {
                tlsSocket = null
            }
        }

        fun promoteToActive(
            sslSocket: SSLSocket,
            isAborted: () -> Boolean,
            onPromoted: () -> Unit
        ): Boolean = synchronized(lock) {
            if (isAborted()) return false
            activeSocket = sslSocket
            if (tlsSocket === sslSocket) {
                tlsSocket = null
            }
            onPromoted()
            true
        }

        fun clearActive(socket: Socket, onCleared: () -> Unit) = synchronized(lock) {
            if (activeSocket === socket) {
                activeSocket = null
            }
            onCleared()
        }

        fun drainAll(
            shouldDrain: () -> Boolean = { true },
            onDrain: () -> Unit
        ): List<Socket> = synchronized(lock) {
            if (!shouldDrain()) return emptyList()
            onDrain()
            val drained = ArrayList<Socket>(3)
            connectSocket?.let { drained += it; connectSocket = null }
            tlsSocket?.let { drained += it; tlsSocket = null }
            activeSocket?.let { drained += it; activeSocket = null }
            drained
        }
    }

    private fun ensureSessionReady(alreadyReady: Boolean, host: String, protocol: String = "TLS"): Boolean {
        if (alreadyReady) return true
        backoffMs = INITIAL_BACKOFF_MS
        updateState(true, PairingState.PAIRED, "Remote v2 đã kết nối ($host, $protocol)")
        return true
    }

    private fun updateState(connected: Boolean, state: PairingState, detail: String) {
        connectedFlag.set(connected)
        stateRef.set(state)
        onStateChanged(connected, state, detail)
    }

    private fun closeQuietly(socket: Socket?) {
        if (socket == null) return
        try {
            socket.close()
        } catch (_: Throwable) {
        }
    }

    private class ConnectAttemptFailedException(message: String, cause: Throwable?) : IOException(message, cause)

    private class TlsHandshakeDropException(cause: Throwable, val diagnostic: String = "") :
        IOException(cause.message, cause)

    companion object {
        const val PAIRING_PORT = 6467
        const val REMOTE_PORT = 6466

        /**
         * PING(1) | KEY(2) | POWER(32) | VOLUME(64) | APP_LINK(512) = 0x263.
         * Explicitly excludes IME(4) so the on-screen keyboard on TV stays unaffected.
         */
        const val REQUESTED_FEATURES = 0x263

        private const val CONNECT_TIMEOUT_MS = 2_500
        private const val PAIRING_READ_TIMEOUT_MS = 10_000
        private const val INITIAL_BACKOFF_MS = 2_000L
        private const val POST_PAIRING_CONNECT_DELAY_MS = 1_200L
        private const val HANDSHAKE_DROP_RETRY_MS = 1_200L
        private const val MAX_HANDSHAKE_DROPS_BEFORE_UNPAIR = 3
        private const val MAX_BACKOFF_MS = 30_000L

        internal fun discoverCandidateHosts(preferredHost: String? = null): List<String> {
            val lanIps = ArrayList<String>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            addr.hostAddress?.let { lanIps += it }
                        }
                    }
                }
            } catch (_: Throwable) {
                // Keep loopback candidate even if NetworkInterface enumeration is restricted.
            }
            return orderCandidateHosts(lanIps, preferredHost)
        }

        internal fun orderCandidateHosts(
            discoveredLanHosts: List<String>,
            preferredHost: String? = null
        ): List<String> {
            val rfc1918 = LinkedHashSet<String>()
            val otherNonLoopback = LinkedHashSet<String>()
            for (raw in discoveredLanHosts) {
                val ip = raw.trim()
                if (ip.isEmpty() || ip.startsWith("127.") || ip.startsWith("169.254.")) continue
                if (isRfc1918Ipv4(ip)) {
                    rfc1918 += ip
                } else {
                    otherNonLoopback += ip
                }
            }
            val ordered = LinkedHashSet<String>()
            ordered += rfc1918
            ordered += "127.0.0.1"
            ordered += otherNonLoopback

            if (preferredHost.isNullOrBlank() || preferredHost !in ordered) {
                return ordered.toList()
            }
            return buildList {
                add(preferredHost)
                for (host in ordered) {
                    if (host != preferredHost) add(host)
                }
            }
        }

        private fun isRfc1918Ipv4(ip: String): Boolean {
            if (ip.startsWith("192.168.") || ip.startsWith("10.")) return true
            if (ip.startsWith("172.")) {
                val secondOctet = ip.substringAfter("172.").substringBefore('.').toIntOrNull() ?: return false
                return secondOctet in 16..31
            }
            return false
        }
    }
}
