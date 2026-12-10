package com.tv360.bridge.atvremote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class TvCertStoreTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun ensureKeyAndCertCreatesValidRsa2048X509V3AndPersistsAcrossReload() {
        val certDir = tempFolder.newFolder("certs")
        val store1 = TvCertStore(certDir)

        val (priv1, cert1) = store1.ensureKeyAndCert()

        assertEquals(3, cert1.version)
        assertTrue(cert1.serialNumber.signum() > 0)
        assertTrue(cert1.subjectX500Principal.name.contains("CN=TV360 Bridge"))
        assertEquals(cert1.subjectX500Principal, cert1.issuerX500Principal)
        assertEquals("SHA256withRSA", cert1.sigAlgName)
        cert1.checkValidity()
        cert1.verify(cert1.publicKey)

        val rsaPub = cert1.publicKey as RSAPublicKey
        assertEquals(2048, rsaPub.modulus.bitLength())

        assertTrue(File(certDir, "atv_client.key").exists())
        assertTrue(File(certDir, "atv_client.crt").exists())

        // Reload with a fresh TvCertStore instance and verify identical key + certificate bytes
        val store2 = TvCertStore(certDir)
        val (priv2, cert2) = store2.ensureKeyAndCert()
        assertArrayEquals(priv1.encoded, priv2.encoded)
        assertArrayEquals(cert1.encoded, cert2.encoded)

        // Verify paired flag persistence
        assertFalse(store1.isPaired)
        store1.isPaired = true
        assertTrue(File(certDir, "atv_paired").exists())
        assertTrue(store2.isPaired)
        store2.isPaired = false
        assertFalse(store1.isPaired)
        assertFalse(File(certDir, "atv_paired").exists())
    }

    @Test
    fun toUnsignedBigEndianStripsLeadingZeroSignByteFrom257ByteModulus() {
        val raw256 = ByteArray(256) { 0xFF.toByte() }
        val signedBigInt = BigInteger(1, raw256)
        assertEquals(257, signedBigInt.toByteArray().size)
        assertEquals(0.toByte(), signedBigInt.toByteArray()[0])

        val unsigned = TvCertStore.toUnsignedBigEndian(signedBigInt)
        assertEquals(256, unsigned.size)
        assertArrayEquals(raw256, unsigned)

        // Small edge cases
        assertArrayEquals(byteArrayOf(0x00), TvCertStore.toUnsignedBigEndian(BigInteger.ZERO))
        assertArrayEquals(byteArrayOf(0x01, 0x00, 0x01), TvCertStore.toUnsignedBigEndian(BigInteger.valueOf(65537)))
    }

    @Test
    fun computePairingSecretMatchesSha256VectorAndRejectsInvalidHexPins() {
        val clientStore = TvCertStore(tempFolder.newFolder("client"))
        val serverStore = TvCertStore(tempFolder.newFolder("server"))
        val (_, clientCert) = clientStore.ensureKeyAndCert()
        val (_, serverCert) = serverStore.ensureKeyAndCert()

        val clientPub = clientCert.publicKey as RSAPublicKey
        val serverPub = serverCert.publicKey as RSAPublicKey

        val nonceBytes = byteArrayOf(0xAB.toByte(), 0xCD.toByte())
        val expectedDigest = MessageDigest.getInstance("SHA-256").apply {
            update(TvCertStore.toUnsignedBigEndian(clientPub.modulus))
            update(TvCertStore.toUnsignedBigEndian(clientPub.publicExponent))
            update(TvCertStore.toUnsignedBigEndian(serverPub.modulus))
            update(TvCertStore.toUnsignedBigEndian(serverPub.publicExponent))
            update(nonceBytes)
        }.digest()

        val prefixHex = String.format(Locale.US, "%02X", expectedDigest[0].toInt() and 0xFF)
        val validPin = "${prefixHex}ABCD"

        val secretResult = TvCertStore.computePairingSecret(clientCert, serverCert, validPin)
        assertTrue(secretResult.isSuccess)
        val secretBytes = secretResult.getOrThrow()
        assertEquals(32, secretBytes.size)
        assertArrayEquals(expectedDigest, secretBytes)

        // Lowercase and surrounding whitespace should also succeed
        val lowercaseResult = TvCertStore.computePairingSecret(
            clientCert,
            serverCert,
            "  ${validPin.lowercase(Locale.US)}  "
        )
        assertTrue(lowercaseResult.isSuccess)
        assertArrayEquals(expectedDigest, lowercaseResult.getOrThrow())

        // Wrong 2-char prefix (flip bit in first byte)
        val badPrefixHex = String.format(Locale.US, "%02X", (expectedDigest[0].toInt() xor 0x01) and 0xFF)
        assertTrue(
            TvCertStore.computePairingSecret(clientCert, serverCert, "${badPrefixHex}ABCD").isFailure
        )

        // Malformed lengths & non-hex characters
        assertTrue(TvCertStore.computePairingSecret(clientCert, serverCert, "").isFailure)
        assertTrue(TvCertStore.computePairingSecret(clientCert, serverCert, "12345").isFailure)
        assertTrue(TvCertStore.computePairingSecret(clientCert, serverCert, "1234567").isFailure)
        assertTrue(TvCertStore.computePairingSecret(clientCert, serverCert, "ZZZZZZ").isFailure)
        assertTrue(TvCertStore.computePairingSecret(clientCert, serverCert, "${prefixHex}12G4").isFailure)
    }

    @Test
    fun createSslContextCompletesMutualTlsHandshakeAndFramedProtoExchange() {
        val clientStore = TvCertStore(tempFolder.newFolder("tls-client"))
        val serverStore = TvCertStore(tempFolder.newFolder("tls-server"))
        val (_, clientCert) = clientStore.ensureKeyAndCert()
        val (_, serverCert) = serverStore.ensureKeyAndCert()

        val clientCtx = clientStore.createSslContext()
        val serverCtx = serverStore.createSslContext()

        val executor = Executors.newSingleThreadExecutor()
        val serverSocket = (serverCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }

        try {
            val serverFuture = executor.submit<Pair<ByteArray, TvRemoteEvent>> {
                (serverSocket.accept() as SSLSocket).use { accepted ->
                    accepted.startHandshake()
                    val seenClientCert = accepted.session.peerCertificates[0].encoded
                    val frame = ProtoWire.readFramed(accepted.inputStream)!!
                    seenClientCert to ProtoWire.decodeRemoteMessage(frame)
                }
            }

            (clientCtx.socketFactory.createSocket("127.0.0.1", serverSocket.localPort) as SSLSocket).use { client ->
                client.startHandshake()
                assertArrayEquals(serverCert.encoded, client.session.peerCertificates[0].encoded)
                ProtoWire.writeFramed(client.outputStream, ProtoWire.encodeRemoteKeyInject(23, 3))
            }

            val (seenClientCert, event) = serverFuture.get(5, TimeUnit.SECONDS)
            assertArrayEquals(clientCert.encoded, seenClientCert)
            assertEquals(TvRemoteEvent.RemoteKeyInject(23, 3), event)
        } finally {
            serverSocket.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun remoteClientCompletesPairingAndRemoteControlOverLoopbackTls() {
        val clientStore = TvCertStore(tempFolder.newFolder("e2e-client"))
        val serverStore = TvCertStore(tempFolder.newFolder("e2e-server"))
        val (_, clientCert) = clientStore.ensureKeyAndCert()
        val (_, serverCert) = serverStore.ensureKeyAndCert()
        val serverCtx = serverStore.createSslContext()

        val pairingServer = (serverCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = false
        }
        val remoteServer = (serverCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }

        val executor = Executors.newFixedThreadPool(2)
        val connectedLatch = CountDownLatch(1)
        val powerLatch = CountDownLatch(1)
        val volumeLatch = CountDownLatch(1)
        val commandsDoneLatch = CountDownLatch(1)
        val powerObserved = AtomicBoolean(false)
        val volumeObserved = AtomicReference("")
        val clientReplyConfigureCode = AtomicReference(0)
        val pingRespObserved = AtomicReference(0)
        val keyObserved = AtomicReference<TvRemoteEvent.RemoteKeyInject?>()
        val appLinkObserved = AtomicReference<TvRemoteEvent.RemoteAppLinkLaunchRequest?>()

        val client = AndroidTvRemoteClient(
            certStore = clientStore,
            onStateChanged = { connected, state, _ ->
                if (connected && state == PairingState.PAIRED) {
                    connectedLatch.countDown()
                }
            },
            onTvPowerChanged = { on ->
                powerObserved.set(on)
                powerLatch.countDown()
            },
            onVolumeChanged = { level, max, muted ->
                volumeObserved.set("$level/$max/$muted")
                volumeLatch.countDown()
            },
            pairingPort = pairingServer.localPort,
            remotePort = remoteServer.localPort
        )

        try {
            val nonceBytes = byteArrayOf(0x12, 0x34)
            val expectedPin = computeExpectedHexPin(clientCert, serverCert, nonceBytes)
            val expectedPinFuture = executor.submit<String> {
                (pairingServer.accept() as SSLSocket).use { sock ->
                    sock.startHandshake()
                    val inp = sock.inputStream
                    val out = sock.outputStream

                    val req = ProtoWire.decodeOuterMessage(ProtoWire.readFramed(inp)!!)
                    assertEquals(PoloPayloadType.PAIRING_REQUEST, req.payloadType)
                    ProtoWire.writeFramed(out, encodeOuter(11, encodeStrField(1, "TV360 Loopback")))

                    val opts = ProtoWire.decodeOuterMessage(ProtoWire.readFramed(inp)!!)
                    assertEquals(PoloPayloadType.OPTIONS, opts.payloadType)
                    ProtoWire.writeFramed(out, encodeOuter(20, encodeVarintField(3, 2)))

                    val cfg = ProtoWire.decodeOuterMessage(ProtoWire.readFramed(inp)!!)
                    assertEquals(PoloPayloadType.CONFIGURATION, cfg.payloadType)
                    ProtoWire.writeFramed(out, encodeOuter(31, ByteArray(0)))

                    val secretFrame = ProtoWire.decodeOuterMessage(ProtoWire.readFramed(inp)!!)
                    assertEquals(PoloPayloadType.SECRET, secretFrame.payloadType)
                    val secretBytes = secretFrame.secret!!
                    ProtoWire.writeFramed(out, encodeOuter(41, encodeBytesField(1, secretBytes)))
                    expectedPin
                }
            }

            val remoteFuture = executor.submit {
                (remoteServer.accept() as SSLSocket).use { sock ->
                    sock.startHandshake()
                    val inp = sock.inputStream
                    val out = sock.outputStream

                    // Send RemoteConfigure advertising 0x267 (includes IME=4) -> expect client masks to 0x263
                    ProtoWire.writeFramed(
                        out,
                        encodeBytesField(1, encodeVarintField(1, 0x267))
                    )
                    val cfgReply = ProtoWire.decodeRemoteMessage(ProtoWire.readFramed(inp)!!)
                        as TvRemoteEvent.RemoteConfigure
                    clientReplyConfigureCode.set(cfgReply.code1)

                    // Send RemoteSetActive -> expect RemoteSetActive reply
                    ProtoWire.writeFramed(out, encodeBytesField(2, encodeVarintField(1, 0x263)))
                    val activeReply = ProtoWire.decodeRemoteMessage(ProtoWire.readFramed(inp)!!)
                        as TvRemoteEvent.RemoteSetActive
                    assertEquals(0x263, activeReply.active)

                    // Send RemotePingRequest, RemoteStart, RemoteSetVolumeLevel
                    ProtoWire.writeFramed(
                        out,
                        encodeBytesField(8, encodeVarintField(1, 77) + encodeVarintField(2, 1))
                    )
                    val pong = ProtoWire.decodeRemoteMessage(ProtoWire.readFramed(inp)!!)
                        as TvRemoteEvent.RemotePingResponse
                    pingRespObserved.set(pong.val1)

                    ProtoWire.writeFramed(out, encodeBytesField(40, encodeVarintField(1, 1)))
                    ProtoWire.writeFramed(
                        out,
                        encodeBytesField(
                            50,
                            encodeStrField(3, "TV360") +
                                encodeVarintField(6, 15) +
                                encodeVarintField(7, 9) +
                                encodeVarintField(8, 0)
                        )
                    )

                    val keyMsg = ProtoWire.decodeRemoteMessage(ProtoWire.readFramed(inp)!!)
                        as TvRemoteEvent.RemoteKeyInject
                    keyObserved.set(keyMsg)

                    val appMsg = ProtoWire.decodeRemoteMessage(ProtoWire.readFramed(inp)!!)
                        as TvRemoteEvent.RemoteAppLinkLaunchRequest
                    appLinkObserved.set(appMsg)
                    commandsDoneLatch.countDown()
                }
            }

            val startRes = client.startPairing()
            assertTrue("startPairing failed: ${startRes.exceptionOrNull()}", startRes.isSuccess)
            assertEquals(PairingState.AWAITING_CODE, client.pairingState)

            val finishRes = client.finishPairing(expectedPin)
            assertTrue("finishPairing failed: ${finishRes.exceptionOrNull()}", finishRes.isSuccess)
            assertEquals(expectedPin, expectedPinFuture.get(5, TimeUnit.SECONDS))
            assertTrue(clientStore.isPaired)

            assertTrue("Remote session did not connect in time", connectedLatch.await(5, TimeUnit.SECONDS))
            assertTrue(client.isConnected)
            assertTrue("Power state not received", powerLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Volume state not received", volumeLatch.await(5, TimeUnit.SECONDS))

            assertTrue(client.sendKey(23).isSuccess)
            assertTrue(client.launchAppLink("https://www.youtube.com/watch?v=abc").isSuccess)
            assertTrue(commandsDoneLatch.await(5, TimeUnit.SECONDS))
            remoteFuture.get(5, TimeUnit.SECONDS)

            assertEquals(0x263, clientReplyConfigureCode.get())
            assertEquals(77, pingRespObserved.get())
            assertTrue(powerObserved.get())
            assertEquals("9/15/false", volumeObserved.get())
            assertEquals(TvRemoteEvent.RemoteKeyInject(23, 3), keyObserved.get())
            assertEquals(
                TvRemoteEvent.RemoteAppLinkLaunchRequest("https://www.youtube.com/watch?v=abc"),
                appLinkObserved.get()
            )
        } finally {
            client.shutdown()
            pairingServer.close()
            remoteServer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun remoteClientUnpairsWhenServerRejectsClientCertificate() {
        val clientStore = TvCertStore(tempFolder.newFolder("reject-client"))
        val serverStore = TvCertStore(tempFolder.newFolder("reject-server"))
        clientStore.ensureKeyAndCert()
        clientStore.isPaired = true

        val rejectingCtx = buildServerSslContext(serverStore) { _, _ ->
            throw CertificateException("Client cert revoked on TV")
        }

        val remoteServer = (rejectingCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }
        val unpairedLatch = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val client = AndroidTvRemoteClient(
            certStore = clientStore,
            onStateChanged = { connected, state, _ ->
                if (!connected && state == PairingState.UNPAIRED) {
                    unpairedLatch.countDown()
                }
            },
            onTvPowerChanged = {},
            onVolumeChanged = { _, _, _ -> },
            pairingPort = remoteServer.localPort,
            remotePort = remoteServer.localPort,
            postPairingConnectDelayMs = 100L,
            handshakeDropRetryMs = 150L
        )

        try {
            executor.submit {
                while (!remoteServer.isClosed) {
                    try {
                        (remoteServer.accept() as SSLSocket).use { it.startHandshake() }
                    } catch (_: Throwable) {
                        // Expected TLS handshake rejection or server close
                    }
                }
            }
            client.start()
            assertTrue("Expected UNPAIRED callback after TLS cert rejection", unpairedLatch.await(5, TimeUnit.SECONDS))
            assertFalse(clientStore.isPaired)
            assertEquals(PairingState.UNPAIRED, client.pairingState)
            assertFalse(client.isConnected)
        } finally {
            client.shutdown()
            remoteServer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun pairedCertSurvivesPreNtpPastAndFutureClocksWithoutOverwrite() {
        val certDir = tempFolder.newFolder("rtc-certs")
        val time2026Ms = 1_767_225_600_000L // 2026-01-01T00:00:00Z
        val time1970Ms = 0L // Pre-NTP boot RTC loss
        val time2099Ms = 4_070_908_800_000L // 2099-01-01T00:00:00Z

        val initialStore = TvCertStore(certDir, clockMs = { time2026Ms })
        val (origPriv, origCert) = initialStore.ensureKeyAndCert()
        initialStore.isPaired = true

        // Pre-NTP 1970 clock must preserve exact paired key + cert without overwriting
        val preNtpStore = TvCertStore(certDir, clockMs = { time1970Ms })
        val (preNtpPriv, preNtpCert) = preNtpStore.ensureKeyAndCert()
        assertArrayEquals(origPriv.encoded, preNtpPriv.encoded)
        assertArrayEquals(origCert.encoded, preNtpCert.encoded)

        // Far-future 2099 clock when paired must also preserve exact paired key + cert
        val futureStore = TvCertStore(certDir, clockMs = { time2099Ms })
        val (futurePriv, futureCert) = futureStore.ensureKeyAndCert()
        assertArrayEquals(origPriv.encoded, futurePriv.encoded)
        assertArrayEquals(origCert.encoded, futureCert.encoded)

        // Even when generated at 1970-01-01 pre-NTP, cert must be valid both in 1970 and 2026
        val boot1970Dir = tempFolder.newFolder("boot-1970")
        val boot1970Store = TvCertStore(boot1970Dir, clockMs = { time1970Ms })
        val (_, boot1970Cert) = boot1970Store.ensureKeyAndCert()
        boot1970Cert.checkValidity(Date(time1970Ms))
        boot1970Cert.checkValidity(Date(time2026Ms))
    }

    @Test
    fun failedRePairingWhenAlreadyPairedResumesRemoteReconnect() {
        val clientStore = TvCertStore(tempFolder.newFolder("repair-client"))
        val serverStore = TvCertStore(tempFolder.newFolder("repair-server"))
        clientStore.ensureKeyAndCert()
        clientStore.isPaired = true
        val serverCtx = serverStore.createSslContext()

        val remoteServer = (serverCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }
        // Closed port for unreachable pairing test
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

        val executor = Executors.newSingleThreadExecutor()
        val connectedCount = AtomicInteger(0)
        val firstConnectLatch = CountDownLatch(1)
        val reconnectedLatch = CountDownLatch(1)

        val client = AndroidTvRemoteClient(
            certStore = clientStore,
            onStateChanged = { connected, state, _ ->
                if (connected && state == PairingState.PAIRED) {
                    val count = connectedCount.incrementAndGet()
                    if (count == 1) firstConnectLatch.countDown()
                    if (count >= 2) reconnectedLatch.countDown()
                }
            },
            onTvPowerChanged = {},
            onVolumeChanged = { _, _, _ -> },
            pairingPort = closedPort,
            remotePort = remoteServer.localPort
        )

        try {
            executor.submit { serveRemoteHandshakes(remoteServer) }

            client.start()
            assertTrue("Initial remote connection failed", firstConnectLatch.await(5, TimeUnit.SECONDS))

            // Failed re-pairing (unreachable pairing port) must resume port 6466 connection automatically
            val pairFail = client.startPairing()
            assertTrue(pairFail.isFailure)
            assertTrue(clientStore.isPaired)
            assertEquals(PairingState.PAIRED, client.pairingState)
            assertTrue(
                "Expected automatic reconnect to port 6466 after failed re-pair",
                reconnectedLatch.await(5, TimeUnit.SECONDS)
            )
            assertTrue(client.isConnected)
        } finally {
            client.shutdown()
            remoteServer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun failedFinishRePairingWhenAlreadyPairedResumesRemoteReconnect() {
        val clientStore = TvCertStore(tempFolder.newFolder("finish-repair-client"))
        val serverStore = TvCertStore(tempFolder.newFolder("finish-repair-server"))
        val (_, clientCert) = clientStore.ensureKeyAndCert()
        val (_, serverCert) = serverStore.ensureKeyAndCert()
        clientStore.isPaired = true
        val serverCtx = serverStore.createSslContext()

        val pairingServer = (serverCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = false
        }
        val remoteServer = (serverCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }

        val executor = Executors.newFixedThreadPool(2)
        val connectedCount = AtomicInteger(0)
        val firstConnectLatch = CountDownLatch(1)
        val reconnectedLatch = CountDownLatch(1)

        val client = AndroidTvRemoteClient(
            certStore = clientStore,
            onStateChanged = { connected, state, _ ->
                if (connected && state == PairingState.PAIRED) {
                    val count = connectedCount.incrementAndGet()
                    if (count == 1) firstConnectLatch.countDown()
                    if (count >= 2) reconnectedLatch.countDown()
                }
            },
            onTvPowerChanged = {},
            onVolumeChanged = { _, _, _ -> },
            pairingPort = pairingServer.localPort,
            remotePort = remoteServer.localPort
        )

        try {
            executor.submit { serveRemoteHandshakes(remoteServer) }
            executor.submit {
                try {
                    (pairingServer.accept() as SSLSocket).use { sock ->
                        sock.startHandshake()
                        ProtoWire.readFramed(sock.inputStream) // PairingRequest
                        ProtoWire.writeFramed(sock.outputStream, encodeOuter(11, encodeStrField(1, "TV360")))
                        ProtoWire.readFramed(sock.inputStream) // Options
                        ProtoWire.writeFramed(sock.outputStream, encodeOuter(20, encodeVarintField(3, 2)))
                        ProtoWire.readFramed(sock.inputStream) // Configuration
                        ProtoWire.writeFramed(sock.outputStream, encodeOuter(31, ByteArray(0)))
                        ProtoWire.readFramed(sock.inputStream) // Secret
                        // Reject secret with STATUS_BAD_SECRET = 402
                        ProtoWire.writeFramed(
                            sock.outputStream,
                            encodeVarintField(1, 2) + encodeVarintField(2, POLO_STATUS_BAD_SECRET)
                        )
                    }
                } catch (_: Throwable) {
                }
            }

            client.start()
            assertTrue("Initial remote connection failed", firstConnectLatch.await(5, TimeUnit.SECONDS))

            assertTrue(client.startPairing().isSuccess)
            val pin = computeExpectedHexPin(clientCert, serverCert, byteArrayOf(0x12, 0x34))
            val finishFail = client.finishPairing(pin)
            assertTrue(finishFail.isFailure)
            assertTrue(clientStore.isPaired)
            assertEquals(PairingState.PAIRED, client.pairingState)
            assertTrue(
                "Expected automatic reconnect to port 6466 after failed finishPairing",
                reconnectedLatch.await(5, TimeUnit.SECONDS)
            )
            assertTrue(client.isConnected)
        } finally {
            client.shutdown()
            pairingServer.close()
            remoteServer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun singleTransientHandshakeFailureDoesNotUnpairAndRecovers() {
        val clientStore = TvCertStore(tempFolder.newFolder("transient-client"))
        val serverStore = TvCertStore(tempFolder.newFolder("transient-server"))
        clientStore.ensureKeyAndCert()
        clientStore.isPaired = true

        val attemptCounter = AtomicInteger(0)
        val transientCtx = buildServerSslContext(serverStore) { _, _ ->
            if (attemptCounter.incrementAndGet() == 1) {
                throw CertificateException("Transient Conscrypt startup error")
            }
        }

        val remoteServer = (transientCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }
        val executor = Executors.newSingleThreadExecutor()
        val connectedLatch = CountDownLatch(1)
        val sawUnpaired = AtomicBoolean(false)

        val client = AndroidTvRemoteClient(
            certStore = clientStore,
            onStateChanged = { connected, state, _ ->
                if (state == PairingState.UNPAIRED) sawUnpaired.set(true)
                if (connected && state == PairingState.PAIRED) connectedLatch.countDown()
            },
            onTvPowerChanged = {},
            onVolumeChanged = { _, _, _ -> },
            pairingPort = remoteServer.localPort,
            remotePort = remoteServer.localPort,
            postPairingConnectDelayMs = 100L,
            handshakeDropRetryMs = 150L
        )

        try {
            executor.submit { serveRemoteHandshakes(remoteServer) }

            client.start()
            assertTrue(
                "Expected client to recover from single transient handshake failure without unpairing",
                connectedLatch.await(5, TimeUnit.SECONDS)
            )
            assertFalse("Single transient failure must NOT unpair", sawUnpaired.get())
            assertTrue(clientStore.isPaired)
            assertTrue(client.isConnected)
            assertTrue(attemptCounter.get() >= 2)
        } finally {
            client.shutdown()
            remoteServer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun cancelPairingUnblocksHungTlsHandshakeImmediately() {
        val clientStore = TvCertStore(tempFolder.newFolder("hung-client"))
        val hungTcpServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newFixedThreadPool(2)
        val acceptedLatch = CountDownLatch(1)

        val client = AndroidTvRemoteClient(
            certStore = clientStore,
            onStateChanged = { _, _, _ -> },
            onTvPowerChanged = {},
            onVolumeChanged = { _, _, _ -> },
            pairingPort = hungTcpServer.localPort,
            remotePort = hungTcpServer.localPort
        )

        try {
            val serverSocketHolder = AtomicReference<java.net.Socket?>()
            executor.submit {
                try {
                    val accepted = hungTcpServer.accept()
                    serverSocketHolder.set(accepted)
                    acceptedLatch.countDown()
                    Thread.sleep(10_000)
                } catch (_: Throwable) {
                }
            }

            val startPairingFuture = executor.submit<Result<String>> { client.startPairing() }
            assertTrue("Server did not accept connection", acceptedLatch.await(5, TimeUnit.SECONDS))
            // Brief yield so client advances from TCP connect into SSLSocket.startHandshake()
            Thread.sleep(80)

            val cancelStartNs = System.nanoTime()
            client.cancelPairing()
            val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartNs)

            assertTrue("cancelPairing blocked too long ($cancelElapsedMs ms)", cancelElapsedMs < 1_000)
            val pairResult = startPairingFuture.get(2, TimeUnit.SECONDS)
            assertTrue(pairResult.isFailure)
            serverSocketHolder.get()?.close()
        } finally {
            client.shutdown()
            hungTcpServer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun abortingInFlightRemoteHandshakeForPairingDoesNotTriggerUnpair() {
        val clientStore = TvCertStore(tempFolder.newFolder("abort-remote-client"))
        clientStore.ensureKeyAndCert()
        clientStore.isPaired = true

        val hungRemoteServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val closedPairingPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val executor = Executors.newSingleThreadExecutor()
        val sawUnpaired = AtomicBoolean(false)
        val acceptedCount = AtomicInteger(0)
        val firstAcceptedLatch = CountDownLatch(1)
        val secondAcceptedLatch = CountDownLatch(1)
        val heldSockets = mutableListOf<java.net.Socket>()

        val client = AndroidTvRemoteClient(
            certStore = clientStore,
            onStateChanged = { _, state, _ ->
                if (state == PairingState.UNPAIRED) sawUnpaired.set(true)
            },
            onTvPowerChanged = {},
            onVolumeChanged = { _, _, _ -> },
            pairingPort = closedPairingPort,
            remotePort = hungRemoteServer.localPort
        )

        try {
            executor.submit {
                while (!hungRemoteServer.isClosed) {
                    try {
                        val s = hungRemoteServer.accept()
                        synchronized(heldSockets) { heldSockets += s }
                        val count = acceptedCount.incrementAndGet()
                        if (count == 1) firstAcceptedLatch.countDown()
                        if (count >= 2) secondAcceptedLatch.countDown()
                    } catch (_: Throwable) {
                    }
                }
            }

            client.start()
            assertTrue("Remote handshake 1 did not start", firstAcceptedLatch.await(5, TimeUnit.SECONDS))
            Thread.sleep(60)
            // Abort 1st in-flight remote startHandshake() by invoking startPairing()
            assertTrue(client.startPairing().isFailure)

            // Wait for resumed reconnect to enter 2nd in-flight remote startHandshake(), then abort again
            assertTrue("Remote handshake 2 did not start", secondAcceptedLatch.await(5, TimeUnit.SECONDS))
            Thread.sleep(60)
            assertTrue(client.startPairing().isFailure)

            Thread.sleep(100)
            assertFalse("Locally aborted remote handshakes must NEVER unpair", sawUnpaired.get())
            assertTrue(clientStore.isPaired)
            assertEquals(PairingState.PAIRED, client.pairingState)
        } finally {
            client.shutdown()
            hungRemoteServer.close()
            synchronized(heldSockets) {
                heldSockets.forEach { runCatching { it.close() } }
            }
            executor.shutdownNow()
        }
    }

    @Test
    fun rapidInterleavedStartAndCancelPairingNeverWedgesPairingInProgressOrReconnect() {
        val clientStore = TvCertStore(tempFolder.newFolder("race-client"))
        val serverStore = TvCertStore(tempFolder.newFolder("race-server"))
        clientStore.ensureKeyAndCert()
        clientStore.isPaired = true
        val serverCtx = serverStore.createSslContext()

        val remoteServer = (serverCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }
        val pairingDropServer = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newFixedThreadPool(4)
        val firstConnectLatch = CountDownLatch(1)
        val keyReceivedLatch = CountDownLatch(1)
        val heldPairingSockets = mutableListOf<java.net.Socket>()

        val client = AndroidTvRemoteClient(
            certStore = clientStore,
            onStateChanged = { connected, state, _ ->
                if (connected && state == PairingState.PAIRED) {
                    firstConnectLatch.countDown()
                }
            },
            onTvPowerChanged = {},
            onVolumeChanged = { _, _, _ -> },
            pairingPort = pairingDropServer.localPort,
            remotePort = remoteServer.localPort
        )

        try {
            executor.submit {
                while (!remoteServer.isClosed) {
                    try {
                        (remoteServer.accept() as SSLSocket).use { sock ->
                            sock.startHandshake()
                            ProtoWire.writeFramed(sock.outputStream, encodeBytesField(1, encodeVarintField(1, 0x263)))
                            ProtoWire.decodeRemoteMessage(ProtoWire.readFramed(sock.inputStream)!!)
                            ProtoWire.writeFramed(sock.outputStream, encodeBytesField(2, encodeVarintField(1, 0x263)))
                            ProtoWire.decodeRemoteMessage(ProtoWire.readFramed(sock.inputStream)!!)
                            while (true) {
                                val frame = ProtoWire.readFramed(sock.inputStream) ?: break
                                if (ProtoWire.decodeRemoteMessage(frame) is TvRemoteEvent.RemoteKeyInject) {
                                    keyReceivedLatch.countDown()
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            executor.submit {
                var counter = 0
                while (!pairingDropServer.isClosed) {
                    try {
                        val s = pairingDropServer.accept()
                        synchronized(heldPairingSockets) { heldPairingSockets += s }
                        if (counter++ % 2 == 1) {
                            Thread.sleep(2)
                        }
                        s.close()
                    } catch (_: Throwable) {
                    }
                }
            }

            client.start()
            assertTrue("Initial remote connection failed", firstConnectLatch.await(5, TimeUnit.SECONDS))

            val rounds = 40
            val barrier = CyclicBarrier(2)
            val startWorker = executor.submit {
                for (i in 0 until rounds) {
                    barrier.await(5, TimeUnit.SECONDS)
                    client.startPairing()
                }
            }
            val cancelWorker = executor.submit {
                for (i in 0 until rounds) {
                    barrier.await(5, TimeUnit.SECONDS)
                    if (i % 3 == 0) Thread.yield()
                    client.cancelPairing()
                }
            }

            startWorker.get(15, TimeUnit.SECONDS)
            cancelWorker.get(15, TimeUnit.SECONDS)

            assertFalse("pairingInProgress must NEVER remain stuck true", client.isPairingInProgress)
            assertTrue(clientStore.isPaired)
            assertEquals(PairingState.PAIRED, client.pairingState)

            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!client.isConnected && System.nanoTime() < deadlineNs) {
                Thread.sleep(25)
            }
            assertTrue("Expected port 6466 to reconnect after rapid start/cancel race", client.isConnected)
            assertTrue(client.sendKey(23).isSuccess)
            assertTrue("Expected TV server to receive key after reconnect", keyReceivedLatch.await(5, TimeUnit.SECONDS))
        } finally {
            client.shutdown()
            pairingDropServer.close()
            remoteServer.close()
            synchronized(heldPairingSockets) {
                heldPairingSockets.forEach { runCatching { it.close() } }
            }
            executor.shutdownNow()
        }
    }

    @Test
    fun selfSignedCertIsLeafClientCertWithKeyUsageEkuAndSan() {
        val store = TvCertStore(tempFolder.newFolder("ext-check"))
        val (_, cert) = store.ensureKeyAndCert()

        // Leaf client cert: BasicConstraints cA=FALSE => getBasicConstraints() == -1
        assertEquals(-1, cert.basicConstraints)

        // KeyUsage: digitalSignature (bit 0) + keyEncipherment (bit 2), NOT keyCertSign (bit 5)
        val ku = cert.keyUsage
        assertNotNull("Expected KeyUsage extension", ku)
        assertTrue("Expected digitalSignature=true", ku[0])
        assertTrue("Expected keyEncipherment=true", ku[2])
        assertFalse("Non-CA leaf cert must NOT assert keyCertSign", ku[5])

        // ExtendedKeyUsage: clientAuth (1.3.6.1.5.5.7.3.2) + serverAuth (1.3.6.1.5.5.7.3.1)
        val eku = cert.extendedKeyUsage
        assertNotNull("Expected ExtendedKeyUsage extension", eku)
        assertTrue("Expected clientAuth EKU, got $eku", "1.3.6.1.5.5.7.3.2" in eku)
        assertTrue("Expected serverAuth EKU, got $eku", "1.3.6.1.5.5.7.3.1" in eku)

        // SubjectAlternativeName includes dNSName (tag 2) = "atvremote"
        val sans = cert.subjectAlternativeNames
        assertNotNull("Expected SubjectAlternativeName extension", sans)
        assertTrue(
            "Expected dNSName=atvremote in SANs, got $sans",
            sans.any { entry -> entry.size >= 2 && entry[0] == 2 && entry[1] == "atvremote" }
        )
    }

    @Test
    fun createSslContextUsesTlsDisablesSessionCacheAndRecordsHandshakeTrace() {
        val clientStore = TvCertStore(tempFolder.newFolder("trace-client"))
        val serverStore = TvCertStore(tempFolder.newFolder("trace-server"))
        clientStore.ensureKeyAndCert()
        serverStore.ensureKeyAndCert()

        val trace = TlsHandshakeTrace()
        val clientCtx = clientStore.createSslContext(trace)
        assertEquals("TLS", clientCtx.protocol)
        assertEquals(0, clientCtx.clientSessionContext.sessionCacheSize)

        val serverCtx = serverStore.createSslContext()
        val serverSocket = (serverCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit {
                (serverSocket.accept() as SSLSocket).use { it.startHandshake() }
            }
            (clientCtx.socketFactory.createSocket("127.0.0.1", serverSocket.localPort) as SSLSocket).use { c ->
                c.startHandshake()
            }
            serverFuture.get(5, TimeUnit.SECONDS)

            assertTrue("Expected serverCertChecked=true in trace", trace.serverCertChecked)
            assertTrue("Expected clientAliasCalls >= 1 in trace", trace.clientAliasCalls >= 1)
            assertTrue("Trace summary should include srv=1,cli=", trace.toShortString().contains("srv=1,cli="))
        } finally {
            serverSocket.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun orderCandidateHostsPrefersRfc1918LanBeforeLoopbackAndFiltersLinkLocal() {
        val defaultOrder = AndroidTvRemoteClient.orderCandidateHosts(
            discoveredLanHosts = listOf("169.254.10.20", "192.168.1.50", "10.0.0.8"),
            preferredHost = null
        )
        assertEquals(listOf("192.168.1.50", "10.0.0.8", "127.0.0.1"), defaultOrder)

        val preferredLoopback = AndroidTvRemoteClient.orderCandidateHosts(
            discoveredLanHosts = listOf("192.168.1.50"),
            preferredHost = "127.0.0.1"
        )
        assertEquals(listOf("127.0.0.1", "192.168.1.50"), preferredLoopback)
    }

    @Test
    fun remoteClientFallsBackToTls12WhenServerDropsFirstDefaultHandshake() {
        val clientStore = TvCertStore(tempFolder.newFolder("tls12-client"))
        val serverStore = TvCertStore(tempFolder.newFolder("tls12-server"))
        clientStore.ensureKeyAndCert()
        clientStore.isPaired = true
        val serverCtx = serverStore.createSslContext()

        val remoteServer = (serverCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
            enabledProtocols = arrayOf("TLSv1.2")
        }
        val executor = Executors.newSingleThreadExecutor()
        val connectedLatch = CountDownLatch(1)
        val negotiatedProtocol = AtomicReference("")
        val seenConnections = AtomicInteger(0)

        val client = AndroidTvRemoteClient(
            certStore = clientStore,
            onStateChanged = { connected, state, _ ->
                if (connected && state == PairingState.PAIRED) connectedLatch.countDown()
            },
            onTvPowerChanged = {},
            onVolumeChanged = { _, _, _ -> },
            pairingPort = remoteServer.localPort,
            remotePort = remoteServer.localPort,
            postPairingConnectDelayMs = 50L,
            handshakeDropRetryMs = 100L,
            candidateHostsProvider = { listOf("127.0.0.1") }
        )

        try {
            executor.submit {
                while (!remoteServer.isClosed) {
                    try {
                        val s = remoteServer.accept() as SSLSocket
                        if (seenConnections.incrementAndGet() == 1) {
                            // Simulate Box closing TCP (EOF) on first default-profile attempt
                            s.close()
                            continue
                        }
                        s.use { sock ->
                            sock.startHandshake()
                            negotiatedProtocol.set(sock.session.protocol)
                            ProtoWire.writeFramed(sock.outputStream, encodeBytesField(1, encodeVarintField(1, 0x263)))
                            ProtoWire.decodeRemoteMessage(ProtoWire.readFramed(sock.inputStream)!!)
                            ProtoWire.writeFramed(sock.outputStream, encodeBytesField(2, encodeVarintField(1, 0x263)))
                            ProtoWire.decodeRemoteMessage(ProtoWire.readFramed(sock.inputStream)!!)
                            while (ProtoWire.readFramed(sock.inputStream) != null) {
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }

            client.start()
            assertTrue("Expected TLSv1.2 fallback to connect immediately", connectedLatch.await(5, TimeUnit.SECONDS))
            assertEquals("TLSv1.2", negotiatedProtocol.get())
            assertTrue(client.isConnected)
        } finally {
            client.shutdown()
            remoteServer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun remoteClientFallsBackToNextHostWhenFirstHostClosesTlsHandshake() {
        val clientStore = TvCertStore(tempFolder.newFolder("hostfb-client"))
        val serverStore = TvCertStore(tempFolder.newFolder("hostfb-server"))
        clientStore.ensureKeyAndCert()
        clientStore.isPaired = true
        val serverCtx = serverStore.createSslContext()

        val goodServer = (serverCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }
        val port = goodServer.localPort
        // Bad server bound on 127.0.0.2 with same port immediately closes TCP (EOF) during TLS handshake
        val badHostServer = ServerSocket(port, 4, InetAddress.getByName("127.0.0.2"))

        val executor = Executors.newFixedThreadPool(2)
        val connectedLatch = CountDownLatch(1)
        val connectedDetail = AtomicReference("")

        val client = AndroidTvRemoteClient(
            certStore = clientStore,
            onStateChanged = { connected, state, detail ->
                if (connected && state == PairingState.PAIRED) {
                    connectedDetail.set(detail)
                    connectedLatch.countDown()
                }
            },
            onTvPowerChanged = {},
            onVolumeChanged = { _, _, _ -> },
            pairingPort = port,
            remotePort = port,
            postPairingConnectDelayMs = 50L,
            handshakeDropRetryMs = 100L,
            candidateHostsProvider = { listOf("127.0.0.2", "127.0.0.1") }
        )

        try {
            executor.submit {
                while (!badHostServer.isClosed) {
                    try {
                        badHostServer.accept().close()
                    } catch (_: Throwable) {
                    }
                }
            }
            executor.submit { serveRemoteHandshakes(goodServer) }

            client.start()
            assertTrue(
                "Expected client to fall back from 127.0.0.2 (EOF) to 127.0.0.1 and connect",
                connectedLatch.await(5, TimeUnit.SECONDS)
            )
            assertTrue("Expected connected detail to mention 127.0.0.1, got ${connectedDetail.get()}", connectedDetail.get().contains("127.0.0.1"))
            assertTrue(client.isConnected)
        } finally {
            client.shutdown()
            badHostServer.close()
            goodServer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun clientPresentsCertificateWhenServerAdvertisesNonMatchingIssuers() {
        val clientStore = TvCertStore(tempFolder.newFolder("issuer-client"))
        val serverStore = TvCertStore(tempFolder.newFolder("issuer-server"))
        val unrelatedIssuerStore = TvCertStore(
            certDir = tempFolder.newFolder("issuer-unrelated"),
            subjectCn = "Google Android TV Remote CA"
        )
        val (_, clientCert) = clientStore.ensureKeyAndCert()
        val (serverPriv, serverCert) = serverStore.ensureKeyAndCert()
        val (_, unrelatedCert) = unrelatedIssuerStore.ensureKeyAndCert()

        val receivedClientCert = AtomicReference<X509Certificate?>()
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("srv", serverPriv, charArrayOf(), arrayOf(serverCert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, charArrayOf())
        }
        val strictIssuerTrust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                require(!chain.isNullOrEmpty()) { "Empty client certificate chain" }
                receivedClientCert.set(chain[0])
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            // Advertise a non-empty, unrelated issuer list just like Android TV port 6466 does.
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(unrelatedCert)
        }
        val serverCtx = SSLContext.getInstance("TLSv1.2").apply {
            init(kmf.keyManagers, arrayOf<TrustManager>(strictIssuerTrust), SecureRandom())
        }

        val serverSocket = (serverCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit<ByteArray> {
                (serverSocket.accept() as SSLSocket).use { s ->
                    s.startHandshake()
                    s.session.peerCertificates[0].encoded
                }
            }
            val clientCtx = clientStore.createSslContext()
            (clientCtx.socketFactory.createSocket("127.0.0.1", serverSocket.localPort) as SSLSocket).use { c ->
                c.startHandshake()
            }
            val peerEncoded = serverFuture.get(5, TimeUnit.SECONDS)
            assertArrayEquals(clientCert.encoded, peerEncoded)
            assertNotNull(receivedClientCert.get())
            assertArrayEquals(clientCert.encoded, receivedClientCert.get()!!.encoded)
        } finally {
            serverSocket.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun twoTransientHandshakeFailuresRecoverWithoutUnpairing() {
        val clientStore = TvCertStore(tempFolder.newFolder("two-transient-client"))
        val serverStore = TvCertStore(tempFolder.newFolder("two-transient-server"))
        clientStore.ensureKeyAndCert()
        clientStore.isPaired = true

        val attemptCounter = AtomicInteger(0)
        val transientCtx = buildServerSslContext(serverStore) { _, _ ->
            if (attemptCounter.incrementAndGet() <= 2) {
                throw CertificateException("Post-pairing TV truststore still reloading")
            }
        }

        val remoteServer = (transientCtx.serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }
        val executor = Executors.newSingleThreadExecutor()
        val connectedLatch = CountDownLatch(1)
        val sawUnpaired = AtomicBoolean(false)

        val client = AndroidTvRemoteClient(
            certStore = clientStore,
            onStateChanged = { connected, state, _ ->
                if (state == PairingState.UNPAIRED) sawUnpaired.set(true)
                if (connected && state == PairingState.PAIRED) connectedLatch.countDown()
            },
            onTvPowerChanged = {},
            onVolumeChanged = { _, _, _ -> },
            pairingPort = remoteServer.localPort,
            remotePort = remoteServer.localPort,
            postPairingConnectDelayMs = 100L,
            handshakeDropRetryMs = 150L
        )

        try {
            executor.submit { serveRemoteHandshakes(remoteServer) }

            client.start()
            assertTrue(
                "Expected client to survive 2 transient post-pairing handshake drops",
                connectedLatch.await(5, TimeUnit.SECONDS)
            )
            assertFalse("Two transient failures must NOT unpair", sawUnpaired.get())
            assertTrue(clientStore.isPaired)
            assertTrue(client.isConnected)
            assertTrue(attemptCounter.get() >= 3)
        } finally {
            client.shutdown()
            remoteServer.close()
            executor.shutdownNow()
        }
    }

    private fun serveRemoteHandshakes(remoteServer: SSLServerSocket) {
        while (!remoteServer.isClosed) {
            try {
                (remoteServer.accept() as SSLSocket).use { sock ->
                    sock.startHandshake()
                    ProtoWire.writeFramed(sock.outputStream, encodeBytesField(1, encodeVarintField(1, 0x263)))
                    ProtoWire.decodeRemoteMessage(ProtoWire.readFramed(sock.inputStream)!!)
                    ProtoWire.writeFramed(sock.outputStream, encodeBytesField(2, encodeVarintField(1, 0x263)))
                    ProtoWire.decodeRemoteMessage(ProtoWire.readFramed(sock.inputStream)!!)
                    while (ProtoWire.readFramed(sock.inputStream) != null) {
                        // keep session open until client closes
                    }
                }
            } catch (_: Throwable) {
                // Server closed or transient client handshake rejection
            }
        }
    }

    private fun buildServerSslContext(
        serverStore: TvCertStore,
        onClientCert: (Array<out X509Certificate>?, String?) -> Unit
    ): SSLContext {
        val (serverPriv, serverCert) = serverStore.ensureKeyAndCert()
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("srv", serverPriv, charArrayOf(), arrayOf(serverCert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, charArrayOf())
        }
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                onClientCert(chain, authType)
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLSv1.2").apply {
            init(kmf.keyManagers, arrayOf<TrustManager>(trust), SecureRandom())
        }
    }

    private fun computeExpectedHexPin(
        clientCert: X509Certificate,
        serverCert: X509Certificate,
        nonceBytes: ByteArray
    ): String {
        val cPub = clientCert.publicKey as RSAPublicKey
        val sPub = serverCert.publicKey as RSAPublicKey
        val hash = MessageDigest.getInstance("SHA-256").apply {
            update(TvCertStore.toUnsignedBigEndian(cPub.modulus))
            update(TvCertStore.toUnsignedBigEndian(cPub.publicExponent))
            update(TvCertStore.toUnsignedBigEndian(sPub.modulus))
            update(TvCertStore.toUnsignedBigEndian(sPub.publicExponent))
            update(nonceBytes)
        }.digest()
        val nonceHex = nonceBytes.joinToString("") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }
        return String.format(Locale.US, "%02X%s", hash[0].toInt() and 0xFF, nonceHex)
    }

    private fun encodeOuter(payloadField: Int, payloadBody: ByteArray): ByteArray {
        return encodeVarintField(1, 2) +
            encodeVarintField(2, 200) +
            encodeBytesField(payloadField, payloadBody)
    }

    private fun encodeVarintField(field: Int, value: Int): ByteArray {
        val out = ByteArrayOutputStream()
        writeRawVarint(out, (field shl 3) or 0)
        writeRawVarint(out, value)
        return out.toByteArray()
    }

    private fun encodeStrField(field: Int, value: String): ByteArray =
        encodeBytesField(field, value.toByteArray(Charsets.UTF_8))

    private fun encodeBytesField(field: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        writeRawVarint(out, (field shl 3) or 2)
        writeRawVarint(out, payload.size)
        out.write(payload)
        return out.toByteArray()
    }

    private fun writeRawVarint(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while (true) {
            if ((v and 0x7F.inv()) == 0) {
                out.write(v)
                return
            }
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
    }
}
