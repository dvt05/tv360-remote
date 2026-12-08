package com.tv360.bridge.atvremote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
        val (serverPriv, serverCert) = serverStore.ensureKeyAndCert()

        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("srv", serverPriv, charArrayOf(), arrayOf(serverCert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, charArrayOf())
        }
        val rejectingTrust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client cert revoked on TV")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val rejectingCtx = SSLContext.getInstance("TLSv1.2").apply {
            init(kmf.keyManagers, arrayOf<TrustManager>(rejectingTrust), SecureRandom())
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
            remotePort = remoteServer.localPort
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
