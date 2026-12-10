package com.tv360.bridge.atvremote

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * Diagnostic snapshot for a single TLS handshake attempt (helps pinpoint whether
 * the TV server closed before ServerHello or after CertificateRequest).
 */
class TlsHandshakeTrace {
    @Volatile var serverCertChecked: Boolean = false
    @Volatile var clientAliasCalls: Int = 0
    @Volatile var lastIssuerCount: Int = 0
    @Volatile var lastKeyTypes: String = ""

    fun toShortString(): String {
        val srv = if (serverCertChecked) 1 else 0
        return "srv=$srv,cli=$clientAliasCalls/iss=$lastIssuerCount"
    }
}

/**
 * Pure-JVM store for Android TV Remote v2 RSA-2048 keypair, self-signed X.509v3 certificate,
 * pairing status flag, mutual-TLS [SSLContext], and Polo pairing secret verification.
 */
class TvCertStore(
    private val certDir: File,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val subjectCn: String = "TV360 Bridge"
) {

    private val keyFile = File(certDir, "atv_client.key")
    private val certFile = File(certDir, "atv_client.crt")
    private val pairedFlagFile = File(certDir, "atv_paired")

    var isPaired: Boolean
        get() = pairedFlagFile.exists()
        set(value) {
            certDir.mkdirs()
            if (value) {
                if (!pairedFlagFile.exists()) {
                    writeAtomically(pairedFlagFile, byteArrayOf('1'.code.toByte()))
                }
            } else if (pairedFlagFile.exists()) {
                pairedFlagFile.delete()
            }
        }

    /**
     * Loads the persisted RSA-2048 key and X.509v3 certificate from [certDir],
     * or generates and saves a fresh pair if absent or invalid.
     */
    @Synchronized
    fun ensureKeyAndCert(): Pair<PrivateKey, X509Certificate> {
        certDir.mkdirs()
        loadValidKeyAndCertOrNull()?.let { return it }

        val keyPair = KeyPairGenerator.getInstance("RSA").apply {
            initialize(2048, SecureRandom())
        }.generateKeyPair()

        val cert = buildSelfSignedX509V3(keyPair)
        writeAtomically(keyFile, keyPair.private.encoded)
        writeAtomically(certFile, cert.encoded)
        return keyPair.private to cert
    }

    /**
     * Builds a TLS [SSLContext] configured with an unconditional client [X509ExtendedKeyManager]
     * (Android Conscrypt's default KeyManager filters by server `certificate_authorities` issuers and
     * omits self-signed client certs on port 6466), disabled client session caching (prevents stale
     * cross-port resumption between 6467 and 6466), and a local-only TrustManager for the TV.
     */
    fun createSslContext(trace: TlsHandshakeTrace? = null): SSLContext {
        val (privateKey, cert) = ensureKeyAndCert()
        val forceClientKeyManager = object : X509ExtendedKeyManager() {
            private fun supportsRsa(keyType: String?): Boolean =
                keyType == null || keyType.contains("RSA", ignoreCase = true)

            private fun recordClientSelection(keyTypes: Array<out String>?, issuers: Array<out Principal>?): String {
                trace?.let {
                    it.clientAliasCalls += 1
                    it.lastIssuerCount = issuers?.size ?: 0
                    it.lastKeyTypes = keyTypes?.joinToString(",").orEmpty()
                }
                return CLIENT_KEY_ALIAS
            }

            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                arrayOf(CLIENT_KEY_ALIAS)

            override fun chooseClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?
            ): String = recordClientSelection(keyType, issuers)

            override fun chooseEngineClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?
            ): String = recordClientSelection(keyType, issuers)

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                if (supportsRsa(keyType)) arrayOf(CLIENT_KEY_ALIAS) else emptyArray()

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?
            ): String? = if (supportsRsa(keyType)) CLIENT_KEY_ALIAS else null

            override fun chooseEngineServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?
            ): String? = if (supportsRsa(keyType)) CLIENT_KEY_ALIAS else null

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == CLIENT_KEY_ALIAS) arrayOf(cert) else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == CLIENT_KEY_ALIAS) privateKey else null
        }
        val trustLocalTv = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                require(!chain.isNullOrEmpty()) { "Empty client certificate chain" }
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                trace?.serverCertChecked = true
                require(!chain.isNullOrEmpty()) { "Empty server certificate chain" }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply {
            init(arrayOf<KeyManager>(forceClientKeyManager), arrayOf<TrustManager>(trustLocalTv), SecureRandom())
            runCatching {
                clientSessionContext?.sessionCacheSize = 0
                clientSessionContext?.sessionTimeout = 0
            }
        }
    }

    private fun loadValidKeyAndCertOrNull(): Pair<PrivateKey, X509Certificate>? {
        if (!keyFile.exists() || !certFile.exists()) return null
        return try {
            val keyBytes = keyFile.readBytes()
            val certBytes = certFile.readBytes()
            val privateKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
            // Skip clock-based checkValidity() so pre-NTP/wrong-RTC boots never destroy stored identity.
            cert.verify(cert.publicKey)
            val privRsa = privateKey as? RSAPrivateCrtKey ?: return null
            val pubRsa = cert.publicKey as? RSAPublicKey ?: return null
            if (privRsa.modulus != pubRsa.modulus) return null
            // If unpaired and upgrading from legacy v2.0.0/v2.0.1 cert, regenerate clean leaf client cert.
            if (!isPaired && (cert.basicConstraints >= 0 || cert.keyUsage == null || cert.extendedKeyUsage == null)) {
                return null
            }
            privateKey to cert
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeAtomically(target: File, data: ByteArray) {
        val tmp = File(certDir, "${target.name}.tmp")
        tmp.writeBytes(data)
        if (!tmp.renameTo(target)) {
            target.writeBytes(data)
            tmp.delete()
        }
    }

    private fun buildSelfSignedX509V3(keyPair: KeyPair): X509Certificate {
        val nowMs = clockMs()
        val notBefore = Date(minOf(nowMs - ONE_DAY_MS, JAN_1_2020_UTC_MS))
        val notAfter = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US).apply {
            timeInMillis = maxOf(nowMs, JAN_1_2026_UTC_MS)
            add(Calendar.YEAR, 20)
        }.time

        // Positive 128-bit serial with MSB cleared and top byte non-zero so DER INTEGER needs no sign pad.
        val serialBytes = ByteArray(16).apply {
            SecureRandom().nextBytes(this)
            this[0] = ((this[0].toInt() and 0x7F) or 0x01).toByte()
        }

        // OID 1.2.840.113549.1.1.11 (sha256WithRSAEncryption) + NULL
        val sigAlgId = derSequence(
            derOid(intArrayOf(1, 2, 840, 113549, 1, 1, 11)),
            byteArrayOf(0x05, 0x00)
        )

        // Issuer / Subject: CN=<subjectCn> (OID 2.5.4.3, UTF8String)
        val dnName = derSequence(
            derSet(
                derSequence(
                    derOid(intArrayOf(2, 5, 4, 3)),
                    derUtf8String(subjectCn)
                )
            )
        )

        val validity = derSequence(
            derTime(notBefore),
            derTime(notAfter)
        )

        // RFC 5280 leaf client X.509v3 extensions:
        // - BasicConstraints (OID 2.5.29.19): cA=FALSE (empty SEQUENCE in DER, non-critical)
        // - KeyUsage (OID 2.5.29.15, critical): digitalSignature (bit 0) | keyEncipherment (bit 2)
        // - ExtendedKeyUsage (OID 2.5.29.37): id-kp-clientAuth + id-kp-serverAuth
        // - SubjectAlternativeName (OID 2.5.29.17): dNSName="atvremote"
        val basicConstraintsExt = derSequence(
            derOid(intArrayOf(2, 5, 29, 19)),
            derOctetString(derSequence())
        )
        val keyUsageExt = derSequence(
            derOid(intArrayOf(2, 5, 29, 15)),
            byteArrayOf(0x01, 0x01, 0xFF.toByte()), // critical = TRUE
            derOctetString(
                derWrap(0x03, byteArrayOf(0x05, 0xA0.toByte())) // BIT STRING: 5 unused bits, bits 0 & 2 set
            )
        )
        val ekuExt = derSequence(
            derOid(intArrayOf(2, 5, 29, 37)),
            derOctetString(
                derSequence(
                    derOid(intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 2)), // id-kp-clientAuth
                    derOid(intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1))  // id-kp-serverAuth
                )
            )
        )
        val sanExt = derSequence(
            derOid(intArrayOf(2, 5, 29, 17)),
            derOctetString(
                derSequence(
                    derWrap(0x82, "atvremote".toByteArray(Charsets.US_ASCII)) // [2] IMPLICIT dNSName
                )
            )
        )
        val extensions = derExplicitTag(3, derSequence(basicConstraintsExt, keyUsageExt, ekuExt, sanExt))

        val tbsCertificate = derSequence(
            derExplicitTag(0, derInteger(BigInteger.valueOf(2))), // v3 = 2
            derIntegerBytes(serialBytes),
            sigAlgId,
            dnName,
            validity,
            dnName,
            keyPair.public.encoded,
            extensions
        )

        val signatureBytes = Signature.getInstance("SHA256withRSA").run {
            initSign(keyPair.private)
            update(tbsCertificate)
            sign()
        }

        val fullCertDer = derSequence(
            tbsCertificate,
            sigAlgId,
            derBitString(signatureBytes)
        )

        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(fullCertDer)) as X509Certificate
        cert.verify(keyPair.public)
        return cert
    }

    private fun derTime(date: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(utc, Locale.US).apply { time = date }
        val year = cal.get(Calendar.YEAR)
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derWrap(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derWrap(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
    }

    private fun derSequence(vararg items: ByteArray): ByteArray = derWrap(0x30, concat(*items))

    private fun derSet(vararg items: ByteArray): ByteArray = derWrap(0x31, concat(*items))

    private fun derExplicitTag(tagIndex: Int, content: ByteArray): ByteArray =
        derWrap(0xA0 or (tagIndex and 0x1F), content)

    private fun derInteger(value: BigInteger): ByteArray = derWrap(0x02, value.toByteArray())

    private fun derIntegerBytes(unsignedPositiveNonZeroTop: ByteArray): ByteArray =
        derWrap(0x02, unsignedPositiveNonZeroTop)

    private fun derUtf8String(text: String): ByteArray =
        derWrap(0x0C, text.toByteArray(Charsets.UTF_8))

    private fun derOctetString(bytes: ByteArray): ByteArray =
        derWrap(0x04, bytes)

    private fun derBitString(bytes: ByteArray): ByteArray {
        val payload = ByteArray(bytes.size + 1)
        payload[0] = 0x00 // 0 unused bits
        System.arraycopy(bytes, 0, payload, 1, bytes.size)
        return derWrap(0x03, payload)
    }

    private fun derOid(arcs: IntArray): ByteArray {
        require(arcs.size >= 2)
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            writeOidComponent(out, arcs[i])
        }
        return derWrap(0x06, out.toByteArray())
    }

    private fun writeOidComponent(out: ByteArrayOutputStream, component: Int) {
        var v = component
        val stack = ByteArray(5)
        var count = 0
        do {
            stack[count++] = (v and 0x7F).toByte()
            v = v ushr 7
        } while (v > 0)
        for (idx in count - 1 downTo 0) {
            val byteVal = stack[idx].toInt() and 0x7F
            out.write(if (idx > 0) byteVal or 0x80 else byteVal)
        }
    }

    private fun derWrap(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(4 + content.size)
        out.write(tag)
        writeDerLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeDerLength(out: ByteArrayOutputStream, length: Int) {
        if (length < 128) {
            out.write(length)
            return
        }
        val bytes = ByteArray(4)
        var n = length
        var count = 0
        while (n > 0) {
            bytes[count++] = (n and 0xFF).toByte()
            n = n ushr 8
        }
        out.write(0x80 or count)
        for (idx in count - 1 downTo 0) {
            out.write(bytes[idx].toInt() and 0xFF)
        }
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, pos, part.size)
            pos += part.size
        }
        return out
    }

    companion object {
        private const val CLIENT_KEY_ALIAS = "atv"
        private const val ONE_DAY_MS = 86_400_000L
        private const val JAN_1_2020_UTC_MS = 1_577_836_800_000L // 2020-01-01T00:00:00Z
        private const val JAN_1_2026_UTC_MS = 1_767_225_600_000L // 2026-01-01T00:00:00Z
        private val HEX_6_REGEX = Regex("^[0-9A-Fa-f]{6}$")

        /**
         * Converts a non-negative [BigInteger] to unsigned big-endian bytes,
         * stripping any leading `0x00` sign byte added by [BigInteger.toByteArray].
         */
        fun toUnsignedBigEndian(value: BigInteger): ByteArray {
            require(value.signum() >= 0) { "Expected non-negative BigInteger" }
            val bytes = value.toByteArray()
            return if (bytes.size > 1 && bytes[0] == 0.toByte()) {
                bytes.copyOfRange(1, bytes.size)
            } else {
                bytes
            }
        }

        /**
         * Computes and verifies the 32-byte Polo pairing secret for 6-character hex PIN:
         * `SHA256(cMod || cExp || sMod || sExp || hexBytes(pin[2..6]))`
         * and checks `hash[0] == hexByte(pin[0..2])`.
         */
        fun computePairingSecret(
            clientCert: X509Certificate,
            serverCert: X509Certificate,
            hexPin6: String
        ): Result<ByteArray> {
            val cleanPin = hexPin6.trim().uppercase(Locale.US)
            if (!HEX_6_REGEX.matches(cleanPin)) {
                return Result.failure(IllegalArgumentException("Mã ghép nối phải gồm đúng 6 ký tự hex (0-9, A-F)"))
            }

            val clientPub = clientCert.publicKey as? RSAPublicKey
                ?: return Result.failure(IllegalStateException("Client certificate is not RSA"))
            val serverPub = serverCert.publicKey as? RSAPublicKey
                ?: return Result.failure(IllegalStateException("Server certificate is not RSA"))

            val pinBytes = decodeHex(cleanPin)
            val digest = MessageDigest.getInstance("SHA-256").apply {
                update(toUnsignedBigEndian(clientPub.modulus))
                update(toUnsignedBigEndian(clientPub.publicExponent))
                update(toUnsignedBigEndian(serverPub.modulus))
                update(toUnsignedBigEndian(serverPub.publicExponent))
                update(pinBytes, 1, 2)
            }.digest()

            if (digest[0] != pinBytes[0]) {
                return Result.failure(
                    IllegalArgumentException("Mã ghép nối không khớp với chứng chỉ TV (sai 2 ký tự đầu)")
                )
            }
            return Result.success(digest)
        }

        private fun decodeHex(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }
}
