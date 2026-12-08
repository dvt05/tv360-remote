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
    private val remotePort: Int = REMOTE_PORT
) {

    private data class PairingSession(
        val socket: SSLSocket,
        val input: InputStream,
        val output: OutputStream,
        val clientCert: X509Certificate,
        val serverCert: X509Certificate,
        val host: String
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
    private val reconnectLock = Any()

    private val shuttingDown = AtomicBoolean(false)
    private val pairingInProgress = AtomicBoolean(false)
    private val pairingCancelled = AtomicBoolean(false)
    private val pairingAttemptSeq = AtomicLong(0L)
    private val connectedFlag = AtomicBoolean(false)
    private val stateRef = AtomicReference(
        if (certStore.isPaired) PairingState.PAIRED else PairingState.UNPAIRED
    )

    @Volatile
    private var activePairing: PairingSession? = null

    @Volatile
    private var pairingConnectSocket: Socket? = null

    @Volatile
    private var pairingTlsSocket: SSLSocket? = null

    @Volatile
    private var activeRemote: RemoteSession? = null

    @Volatile
    private var remoteConnectSocket: Socket? = null

    @Volatile
    private var remoteTlsSocket: SSLSocket? = null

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
        if (stateRef.get() == PairingState.AWAITING_CODE || activePairing != null) return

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
        if (shuttingDown.get()) {
            return Result.failure(IllegalStateException("Remote client đã dừng"))
        }
        val mySeq = pairingAttemptSeq.incrementAndGet()
        pairingInProgress.set(true)
        cancelScheduledReconnect()
        closePairingSocketsQuietly()
        closeRemoteSession()

        synchronized(pairingLock) {
            if (shuttingDown.get() || pairingAttemptSeq.get() != mySeq) {
                return Result.failure(IOException("Phiên ghép đôi đã bị hủy hoặc thay thế"))
            }
            pairingCancelled.set(false)
            closePairingSession()

            return try {
                val (_, clientCert) = certStore.ensureKeyAndCert()
                val sslContext = certStore.createSslContext()

                val (socket, host) = connectTlsWithProbe(
                    sslContext = sslContext,
                    port = pairingPort,
                    readTimeoutMs = PAIRING_READ_TIMEOUT_MS,
                    preferredHost = lastGoodHost,
                    isPairing = true,
                    expectedPairingSeq = mySeq
                )

                if (isPairingAborted(mySeq)) {
                    closeQuietly(socket)
                    return Result.failure(IOException("Phiên ghép đôi đã bị hủy"))
                }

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

                if (isPairingAborted(mySeq)) {
                    closeQuietly(socket)
                    return Result.failure(IOException("Phiên ghép đôi đã bị hủy"))
                }

                activePairing = PairingSession(socket, input, output, clientCert, serverCert, host)
                lastGoodHost = host
                val serverLabel = ack.serverName.ifBlank { host }
                updateState(false, PairingState.AWAITING_CODE, "TV ($serverLabel) đang hiện mã 6 ký tự")
                Result.success("TV ($serverLabel) đang hiển thị mã ghép 6 ký tự")
            } catch (e: Throwable) {
                closePairingSession()
                val isCurrentAttempt = pairingAttemptSeq.get() == mySeq
                if (isCurrentAttempt) {
                    pairingInProgress.set(false)
                }
                if (!shuttingDown.get() && !pairingCancelled.get() && isCurrentAttempt) {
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

                lastGoodHost = session.host
                closePairingSession()
                pairingInProgress.set(false)
                certStore.isPaired = true
                backoffMs = INITIAL_BACKOFF_MS
                handshakeDropCount = 0
                updateState(false, PairingState.PAIRED, "Đã ghép đôi — đang kết nối Remote v2...")
                scheduleReconnect(0L)
                Result.success("Ghép đôi Android TV Remote v2 thành công")
            } catch (e: Throwable) {
                closePairingSession()
                pairingInProgress.set(false)
                if (!shuttingDown.get() && !pairingCancelled.get()) {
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
        pairingAttemptSeq.incrementAndGet()
        pairingCancelled.set(true)
        closePairingSocketsQuietly()
        synchronized(pairingLock) {
            closePairingSession()
            pairingInProgress.set(false)
        }
        if (shuttingDown.get()) return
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
        shuttingDown.set(true)
        pairingAttemptSeq.incrementAndGet()
        pairingCancelled.set(true)
        cancelScheduledReconnect()
        closePairingSocketsQuietly()
        closeRemoteSession()
        closePairingSession()
        connectedFlag.set(false)
        scheduler.shutdownNow()
        remoteExecutor.shutdownNow()
    }

    private fun probeAvailabilityWhenUnpaired() {
        if (shuttingDown.get() || certStore.isPaired || activePairing != null) return
        val reachable = discoverCandidateHosts(lastGoodHost).any { host ->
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
        if (shuttingDown.get() || certStore.isPaired || activePairing != null) return
        if (reachable) {
            updateState(false, PairingState.UNPAIRED, "Sẵn sàng ghép Remote v2 (cổng $pairingPort)")
        } else {
            updateState(false, PairingState.UNAVAILABLE, "Chưa thấy dịch vụ Android TV Remote (cổng $pairingPort)")
        }
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (shuttingDown.get() || !certStore.isPaired || activePairing != null) return
        synchronized(reconnectLock) {
            reconnectFuture?.cancel(false)
            reconnectFuture = scheduler.schedule({
                if (!shuttingDown.get() && certStore.isPaired && activePairing == null) {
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

        var session: RemoteSession? = null
        var receivedAnyValidFrame = false
        var quickRetryMs: Long? = null
        var shouldReschedule = true
        try {
            val sslContext = certStore.createSslContext()
            val (socket, host) = connectTlsWithProbe(
                sslContext = sslContext,
                port = remotePort,
                readTimeoutMs = PAIRING_READ_TIMEOUT_MS,
                preferredHost = lastGoodHost,
                isPairing = false
            )
            if (shuttingDown.get() || pairingInProgress.get() || activePairing != null || !certStore.isPaired) {
                closeQuietly(socket)
                shouldReschedule = false
                return
            }
            // Keep read infinite once TLS handshake completes; server pings keep the session alive.
            socket.soTimeout = 0
            lastGoodHost = host
            session = RemoteSession(socket, socket.inputStream, socket.outputStream, host)
            activeRemote = session
            remoteTlsSocket = null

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
                        sessionReady = ensureSessionReady(sessionReady, host)
                    }

                    is TvRemoteEvent.RemotePingRequest -> {
                        val pong = ProtoWire.encodeRemotePingResponse(event.val1)
                        if (sendSessionFrame(session, pong).isFailure) break
                        sessionReady = ensureSessionReady(sessionReady, host)
                    }

                    is TvRemoteEvent.RemoteStart -> {
                        sessionReady = ensureSessionReady(sessionReady, host)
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
            val locallyClosed = session?.closedLocally == true
            if (!shuttingDown.get() && !locallyClosed && !pairingInProgress.get() && activePairing == null) {
                if (sslEx is SSLHandshakeException || !receivedAnyValidFrame) {
                    val outcome = handleHandshakeRejection(sslEx.message ?: "TLS handshake error")
                    quickRetryMs = outcome.first
                    shouldReschedule = outcome.second
                } else {
                    updateState(false, PairingState.PAIRED, "Mất phiên TLS Remote v2: ${sslEx.message}")
                }
            }
        } catch (dropEx: TlsHandshakeDropException) {
            if (!shuttingDown.get() && !pairingInProgress.get() && activePairing == null) {
                val outcome = handleHandshakeRejection(dropEx.cause?.message ?: "TLS socket closed")
                quickRetryMs = outcome.first
                shouldReschedule = outcome.second
            }
        } catch (e: ConnectAttemptFailedException) {
            handshakeDropCount = 0
            if (!shuttingDown.get() && certStore.isPaired && !pairingInProgress.get() && activePairing == null) {
                updateState(false, PairingState.PAIRED, "Chờ cổng Remote v2 ($remotePort): ${e.message}")
            }
        } catch (e: IOException) {
            val locallyClosed = session?.closedLocally == true
            if (!shuttingDown.get() && !locallyClosed && certStore.isPaired && !pairingInProgress.get() && activePairing == null) {
                updateState(false, PairingState.PAIRED, "Ngắt kết nối Remote v2: ${e.message}")
            }
        } catch (e: Throwable) {
            if (!shuttingDown.get() && certStore.isPaired && !pairingInProgress.get() && activePairing == null) {
                updateState(false, PairingState.PAIRED, "Lỗi Remote v2: ${e.message}")
            }
        } finally {
            closeRemoteSessionIfMatches(session)
            connectedFlag.set(false)
            if (shouldReschedule && !shuttingDown.get() && certStore.isPaired && !pairingInProgress.get() && activePairing == null) {
                val delay = quickRetryMs ?: backoffMs.also {
                    backoffMs = min(backoffMs * 2, MAX_BACKOFF_MS)
                }
                scheduleReconnect(delay)
            }
        }
    }

    /**
     * Requires 2 consecutive handshake failures before clearing `isPaired`, protecting remote boxes
     * from transient Conscrypt socket/TLS errors during TV service startup.
     * Returns `(quickRetryDelayMs, shouldReschedule)`.
     */
    private fun handleHandshakeRejection(reason: String): Pair<Long?, Boolean> {
        handshakeDropCount += 1
        if (handshakeDropCount >= 2) {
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
        updateState(false, PairingState.PAIRED, "Đang xác minh lại chứng chỉ TLS Remote v2...")
        return HANDSHAKE_DROP_RETRY_MS to true
    }

    private fun sendRemotePayload(payload: ByteArray): Result<Unit> {
        val session = activeRemote
            ?: return Result.failure(IllegalStateException("Remote v2 chưa kết nối"))
        val result = sendSessionFrame(session, payload)
        if (result.isFailure && !shuttingDown.get() && certStore.isPaired && activePairing == null) {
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
                closeQuietly(current.socket)
                if (activeRemote === current) {
                    activeRemote = null
                }
                connectedFlag.set(false)
                Result.failure(e)
            }
        }
    }

    /**
     * Connects to [port] over TLS by trying `127.0.0.1` first (unless [preferredHost] already succeeded),
     * falling back to all non-loopback UP IPv4 addresses on local [NetworkInterface]s.
     */
    private fun connectTlsWithProbe(
        sslContext: SSLContext,
        port: Int,
        readTimeoutMs: Int,
        preferredHost: String?,
        isPairing: Boolean,
        expectedPairingSeq: Long = 0L
    ): Pair<SSLSocket, String> {
        val hosts = discoverCandidateHosts(preferredHost)
        var lastConnectError: IOException? = null

        for (host in hosts) {
            if (isConnectAborted(isPairing, expectedPairingSeq)) {
                throw IOException("Đã hủy kết nối")
            }
            val rawSocket = Socket()
            if (isPairing) pairingConnectSocket = rawSocket else remoteConnectSocket = rawSocket
            try {
                rawSocket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            } catch (io: IOException) {
                closeQuietly(rawSocket)
                lastConnectError = io
                continue
            } finally {
                if (isPairing && pairingConnectSocket === rawSocket) {
                    pairingConnectSocket = null
                } else if (!isPairing && remoteConnectSocket === rawSocket) {
                    remoteConnectSocket = null
                }
            }

            if (isConnectAborted(isPairing, expectedPairingSeq)) {
                closeQuietly(rawSocket)
                throw IOException("Đã hủy kết nối")
            }

            // TCP connected on `host:port` — upgrade to TLS and expose sslSocket before blocking in handshake.
            val sslSocket = (sslContext.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket).apply {
                useClientMode = true
                soTimeout = readTimeoutMs
                val allowedProtocols = supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }
                if (allowedProtocols.isNotEmpty()) {
                    enabledProtocols = allowedProtocols.toTypedArray()
                }
            }
            if (isPairing) pairingTlsSocket = sslSocket else remoteTlsSocket = sslSocket
            try {
                sslSocket.startHandshake()
                return sslSocket to host
            } catch (sslEx: SSLException) {
                clearTrackedTlsSocket(isPairing, sslSocket)
                closeQuietly(sslSocket)
                throw sslEx
            } catch (timeoutEx: SocketTimeoutException) {
                clearTrackedTlsSocket(isPairing, sslSocket)
                closeQuietly(sslSocket)
                throw timeoutEx
            } catch (ioEx: IOException) {
                clearTrackedTlsSocket(isPairing, sslSocket)
                closeQuietly(sslSocket)
                throw TlsHandshakeDropException(ioEx)
            } catch (t: Throwable) {
                clearTrackedTlsSocket(isPairing, sslSocket)
                closeQuietly(sslSocket)
                throw t
            }
        }

        throw ConnectAttemptFailedException(
            "Không kết nối được cổng $port trên ${hosts.joinToString(", ")}",
            lastConnectError
        )
    }

    private fun isPairingAborted(expectedPairingSeq: Long): Boolean =
        shuttingDown.get() || pairingCancelled.get() || pairingAttemptSeq.get() != expectedPairingSeq

    private fun isConnectAborted(isPairing: Boolean, expectedPairingSeq: Long): Boolean =
        if (isPairing) {
            isPairingAborted(expectedPairingSeq)
        } else {
            shuttingDown.get() || pairingInProgress.get() || activePairing != null
        }

    private fun clearTrackedTlsSocket(isPairing: Boolean, sslSocket: SSLSocket) {
        if (isPairing && pairingTlsSocket === sslSocket) {
            pairingTlsSocket = null
        } else if (!isPairing && remoteTlsSocket === sslSocket) {
            remoteTlsSocket = null
        }
    }

    private fun closePairingSocketsQuietly() {
        closeQuietly(pairingConnectSocket)
        closeQuietly(pairingTlsSocket)
        closeQuietly(activePairing?.socket)
    }

    private fun readPoloFrame(input: InputStream): PoloOuter {
        val bytes = ProtoWire.readFramed(input)
            ?: throw EOFException("TV đã đóng luồng ghép nối")
        return ProtoWire.decodeOuterMessage(bytes)
    }

    private fun closePairingSession() {
        val session = activePairing
        val rawTls = pairingTlsSocket
        activePairing = null
        pairingTlsSocket = null
        closeQuietly(pairingConnectSocket)
        pairingConnectSocket = null
        closeQuietly(session?.socket)
        if (rawTls !== session?.socket) {
            closeQuietly(rawTls)
        }
    }

    private fun closeRemoteSession() {
        val session = activeRemote
        val rawTls = remoteTlsSocket
        activeRemote = null
        remoteTlsSocket = null
        session?.closedLocally = true
        closeQuietly(remoteConnectSocket)
        remoteConnectSocket = null
        closeQuietly(session?.socket)
        if (rawTls !== session?.socket) {
            closeQuietly(rawTls)
        }
    }

    private fun closeRemoteSessionIfMatches(session: RemoteSession?) {
        if (session == null) return
        session.closedLocally = true
        closeQuietly(session.socket)
        if (activeRemote === session) {
            activeRemote = null
        }
    }

    private fun ensureSessionReady(alreadyReady: Boolean, host: String): Boolean {
        if (alreadyReady) return true
        backoffMs = INITIAL_BACKOFF_MS
        updateState(true, PairingState.PAIRED, "Remote v2 đã kết nối ($host)")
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

    private class TlsHandshakeDropException(cause: Throwable) : IOException(cause.message, cause)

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
        private const val HANDSHAKE_DROP_RETRY_MS = 250L
        private const val MAX_BACKOFF_MS = 30_000L

        internal fun discoverCandidateHosts(preferredHost: String? = null): List<String> {
            val localCandidates = LinkedHashSet<String>()
            localCandidates += "127.0.0.1"
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            addr.hostAddress?.let { localCandidates += it }
                        }
                    }
                }
            } catch (_: Throwable) {
                // Keep loopback candidate even if NetworkInterface enumeration is restricted.
            }
            if (preferredHost.isNullOrBlank() || preferredHost !in localCandidates) {
                return localCandidates.toList()
            }
            return buildList {
                add(preferredHost)
                for (host in localCandidates) {
                    if (host != preferredHost) add(host)
                }
            }
        }
    }
}
