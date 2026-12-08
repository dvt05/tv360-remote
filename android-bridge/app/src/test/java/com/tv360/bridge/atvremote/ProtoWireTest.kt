package com.tv360.bridge.atvremote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class ProtoWireTest {

    @Test
    fun framedRoundTripHandlesEmptySmallMediumMaxAndMultipleFrames() {
        val out = ByteArrayOutputStream()
        val empty = ByteArray(0)
        val small = ByteArray(48) { (it * 3 + 7).toByte() }
        val medium = ByteArray(300) { (it xor 0x5A).toByte() }
        val maxFrame = ByteArray(MAX_FRAME_BYTES) { (it and 0xFF).toByte() }

        ProtoWire.writeFramed(out, empty)
        ProtoWire.writeFramed(out, small)
        ProtoWire.writeFramed(out, medium)
        ProtoWire.writeFramed(out, maxFrame)

        val input = ByteArrayInputStream(out.toByteArray())
        assertArrayEquals(empty, ProtoWire.readFramed(input))
        assertArrayEquals(small, ProtoWire.readFramed(input))
        assertArrayEquals(medium, ProtoWire.readFramed(input))
        assertArrayEquals(maxFrame, ProtoWire.readFramed(input))
        assertNull(ProtoWire.readFramed(input))
    }

    @Test
    fun framedRejectsOversizedFramesMalformedVarintsAndTruncatedStreams() {
        // 1) Length = 65_537 (> MAX_FRAME_BYTES = 65_536) in unsigned varint: 0x81 0x80 0x04
        val oversizedHeader = byteArrayOf(0x81.toByte(), 0x80.toByte(), 0x04) + ByteArray(16)
        try {
            ProtoWire.readFramed(ByteArrayInputStream(oversizedHeader))
            fail("Expected IOException for frame > MAX_FRAME_BYTES")
        } catch (_: IOException) {
            // expected
        }

        // 2) writeFramed must also reject > MAX_FRAME_BYTES
        try {
            ProtoWire.writeFramed(ByteArrayOutputStream(), ByteArray(MAX_FRAME_BYTES + 1))
            fail("Expected IOException when writing frame > MAX_FRAME_BYTES")
        } catch (_: IOException) {
            // expected
        }

        // 3) 6-byte malformed varint (all 0x80 continuation bytes)
        val malformed6Bytes = byteArrayOf(
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(),
            0x80.toByte(), 0x80.toByte(), 0x01
        )
        try {
            ProtoWire.readFramed(ByteArrayInputStream(malformed6Bytes))
            fail("Expected IOException for 6-byte malformed varint")
        } catch (_: IOException) {
            // expected
        }

        // 4) 5-byte overflowing varint (> Int.MAX_VALUE)
        val overflow5Bytes = byteArrayOf(
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(),
            0x80.toByte(), 0x08
        )
        try {
            ProtoWire.readFramed(ByteArrayInputStream(overflow5Bytes))
            fail("Expected IOException for 5-byte overflowing varint")
        } catch (_: IOException) {
            // expected
        }

        // 5) Truncated varint after first byte
        try {
            ProtoWire.readFramed(ByteArrayInputStream(byteArrayOf(0x80.toByte())))
            fail("Expected IOException for truncated varint")
        } catch (_: IOException) {
            // expected
        }

        // 6) Truncated payload body
        try {
            ProtoWire.readFramed(ByteArrayInputStream(byteArrayOf(0x0A, 0x01, 0x02, 0x03)))
            fail("Expected IOException for truncated frame payload")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun encodeRemoteKeyInjectMatchesExactWireFormat() {
        val bytes = ProtoWire.encodeRemoteKeyInject(23, 3)
        // field 10 LD (0x52), len 4 (0x04), field 1 varint 23 (0x08 0x17), field 2 varint 3 (0x10 0x03)
        assertArrayEquals(
            byteArrayOf(0x52, 0x04, 0x08, 0x17, 0x10, 0x03),
            bytes
        )
        // Default direction = 3 (SHORT)
        assertArrayEquals(bytes, ProtoWire.encodeRemoteKeyInject(23))

        val decoded = ProtoWire.decodeRemoteMessage(bytes)
        assertEquals(TvRemoteEvent.RemoteKeyInject(keyCode = 23, direction = 3), decoded)

        // Multi-byte varint keycode (KEYCODE_TV = 170)
        val tvKeyBytes = ProtoWire.encodeRemoteKeyInject(170)
        assertEquals(
            TvRemoteEvent.RemoteKeyInject(keyCode = 170, direction = 3),
            ProtoWire.decodeRemoteMessage(tvKeyBytes)
        )
    }

    @Test
    fun encodeRemoteAppLinkMatchesExactWireFormat() {
        val url = "https://www.youtube.com/watch?v=abc"
        val urlBytes = url.toByteArray(Charsets.UTF_8)
        val encoded = ProtoWire.encodeRemoteAppLink(url)

        val expectedInner = byteArrayOf(0x0A, urlBytes.size.toByte()) + urlBytes
        // field 90 LD: (90 << 3) | 2 = 722 = 0xD2 0x05
        val expected = byteArrayOf(0xD2.toByte(), 0x05, expectedInner.size.toByte()) + expectedInner
        assertArrayEquals(expected, encoded)

        val decoded = ProtoWire.decodeRemoteMessage(encoded)
        assertEquals(TvRemoteEvent.RemoteAppLinkLaunchRequest(appLink = url), decoded)
    }

    @Test
    fun decodeRemoteMessageHandlesConfigureSetActivePingStartVolumeAndError() {
        // 1) RemoteConfigure (field 1): code1=0x267 (includes IME=4 to test client masking), device_info
        val deviceInfo = buildProto {
            stringField(1, "Viettel Box")
            stringField(2, "Viettel")
            varintField(3, 1)
            stringField(4, "1")
            stringField(5, "com.google.android.tv.remote.service")
            stringField(6, "5.2.0")
        }
        val remoteConfigure = buildProto {
            ldField(1, buildProto {
                varintField(1, 0x267)
                ldField(2, deviceInfo)
            })
        }
        val configureEvent = ProtoWire.decodeRemoteMessage(remoteConfigure) as TvRemoteEvent.RemoteConfigure
        assertEquals(0x267, configureEvent.code1)
        assertEquals("Viettel Box", configureEvent.model)
        assertEquals("Viettel", configureEvent.vendor)
        assertEquals("com.google.android.tv.remote.service", configureEvent.packageName)
        assertEquals("5.2.0", configureEvent.appVersion)

        // Verify client encodeRemoteConfigure masks IME (0x263) and round-trips cleanly
        val replyConfigure = ProtoWire.encodeRemoteConfigure(
            code1 = configureEvent.code1 and AndroidTvRemoteClient.REQUESTED_FEATURES,
            packageName = "atvremote",
            appVersion = "1.0.0"
        )
        val decodedReply = ProtoWire.decodeRemoteMessage(replyConfigure) as TvRemoteEvent.RemoteConfigure
        assertEquals(0x263, decodedReply.code1)
        assertEquals("atvremote", decodedReply.packageName)
        assertEquals("1.0.0", decodedReply.appVersion)

        // 2) RemoteSetActive (field 2)
        val setActiveWire = buildProto {
            ldField(2, buildProto { varintField(1, 0x263) })
        }
        assertEquals(
            TvRemoteEvent.RemoteSetActive(active = 0x263),
            ProtoWire.decodeRemoteMessage(setActiveWire)
        )
        assertEquals(
            TvRemoteEvent.RemoteSetActive(active = 0x263),
            ProtoWire.decodeRemoteMessage(ProtoWire.encodeRemoteSetActive(0x263))
        )

        // 3) RemotePingRequest (field 8) + RemotePingResponse (field 9)
        val pingReqWire = buildProto {
            ldField(8, buildProto {
                varintField(1, 42)
                varintField(2, 99)
            })
        }
        assertEquals(
            TvRemoteEvent.RemotePingRequest(val1 = 42, val2 = 99),
            ProtoWire.decodeRemoteMessage(pingReqWire)
        )
        assertEquals(
            TvRemoteEvent.RemotePingResponse(val1 = 42),
            ProtoWire.decodeRemoteMessage(ProtoWire.encodeRemotePingResponse(42))
        )

        // 4) RemoteStart (field 40)
        val startTrueWire = buildProto {
            ldField(40, buildProto { varintField(1, 1) })
        }
        val startFalseWire = buildProto {
            ldField(40, buildProto { varintField(1, 0) })
        }
        assertEquals(TvRemoteEvent.RemoteStart(started = true), ProtoWire.decodeRemoteMessage(startTrueWire))
        assertEquals(TvRemoteEvent.RemoteStart(started = false), ProtoWire.decodeRemoteMessage(startFalseWire))

        // 5) RemoteSetVolumeLevel (field 50)
        val volumeWire = buildProto {
            ldField(50, buildProto {
                stringField(3, "TV360")
                varintField(6, 15)
                varintField(7, 9)
                varintField(8, 0)
            })
        }
        assertEquals(
            TvRemoteEvent.RemoteSetVolumeLevel(
                playerModel = "TV360",
                volumeMax = 15,
                volumeLevel = 9,
                volumeMuted = false
            ),
            ProtoWire.decodeRemoteMessage(volumeWire)
        )

        // 6) RemoteError (field 3)
        val errorWire = buildProto {
            ldField(3, buildProto {
                varintField(1, 1)
                ldField(2, setActiveWire)
            })
        }
        val errEvent = ProtoWire.decodeRemoteMessage(errorWire) as TvRemoteEvent.RemoteError
        assertTrue(errEvent.value)
        assertNotNull(errEvent.nestedEvent)
    }

    @Test
    fun encodeAndDecodePoloOuterPairingMessagesAndBadSecret() {
        // PairingRequest
        val reqOuter = ProtoWire.decodeOuterMessage(
            ProtoWire.encodePairingRequest("atvremote", "TV360 Bridge")
        )
        assertEquals(2, reqOuter.protocolVersion)
        assertEquals(200, reqOuter.status)
        assertEquals(PoloPayloadType.PAIRING_REQUEST, reqOuter.payloadType)
        assertEquals("atvremote", reqOuter.serviceName)
        assertEquals("TV360 Bridge", reqOuter.clientName)

        // PairingRequestAck (field 11)
        val ackWire = buildProto {
            varintField(1, 2)
            varintField(2, 200)
            ldField(11, buildProto { stringField(1, "Android TV") })
        }
        val ack = ProtoWire.decodeOuterMessage(ackWire)
        assertEquals(200, ack.status)
        assertEquals(PoloPayloadType.PAIRING_REQUEST_ACK, ack.payloadType)
        assertEquals("Android TV", ack.serverName)

        // Options (field 20) — client encode + server decode
        val clientOpts = ProtoWire.decodeOuterMessage(ProtoWire.encodePairingOptionsHex6())
        assertEquals(PoloPayloadType.OPTIONS, clientOpts.payloadType)
        assertEquals(1, clientOpts.options?.preferredRole)
        assertEquals(listOf(PoloEncoding(type = 3, symbolLength = 6)), clientOpts.options?.inputEncodings)

        val serverOptsWire = buildProto {
            varintField(1, 2)
            varintField(2, 200)
            ldField(20, buildProto {
                ldField(1, buildProto {
                    varintField(1, 3)
                    varintField(2, 6)
                })
                ldField(2, buildProto {
                    varintField(1, 3)
                    varintField(2, 6)
                })
                varintField(3, 2)
            })
        }
        val serverOpts = ProtoWire.decodeOuterMessage(serverOptsWire)
        assertEquals(PoloPayloadType.OPTIONS, serverOpts.payloadType)
        assertEquals(2, serverOpts.options?.preferredRole)
        assertEquals(listOf(PoloEncoding(3, 6)), serverOpts.options?.outputEncodings)

        // Configuration + ConfigurationAck (field 31)
        val clientCfg = ProtoWire.decodeOuterMessage(ProtoWire.encodePairingConfigHex6())
        assertEquals(PoloPayloadType.CONFIGURATION, clientCfg.payloadType)
        assertEquals(PoloEncoding(3, 6), clientCfg.configurationEncoding)
        assertEquals(1, clientCfg.configurationRole)

        val cfgAckWire = buildProto {
            varintField(1, 2)
            varintField(2, 200)
            ldField(31, ByteArray(0))
        }
        val cfgAck = ProtoWire.decodeOuterMessage(cfgAckWire)
        assertEquals(PoloPayloadType.CONFIGURATION_ACK, cfgAck.payloadType)
        assertEquals(200, cfgAck.status)

        // Secret + SecretAck (field 41)
        val secretBytes = ByteArray(32) { (it + 1).toByte() }
        val encodedSecret = ProtoWire.decodeOuterMessage(ProtoWire.encodePairingSecret(secretBytes))
        assertEquals(PoloPayloadType.SECRET, encodedSecret.payloadType)
        assertArrayEquals(secretBytes, encodedSecret.secret)

        val secretAckWire = buildProto {
            varintField(1, 2)
            varintField(2, 200)
            ldField(41, buildProto { ldField(1, secretBytes) })
        }
        val secretAck = ProtoWire.decodeOuterMessage(secretAckWire)
        assertEquals(PoloPayloadType.SECRET_ACK, secretAck.payloadType)
        assertArrayEquals(secretBytes, secretAck.secret)

        // STATUS_BAD_SECRET = 402
        val badSecretWire = buildProto {
            varintField(1, 2)
            varintField(2, 402)
        }
        val badSecret = ProtoWire.decodeOuterMessage(badSecretWire)
        assertEquals(2, badSecret.protocolVersion)
        assertEquals(402, badSecret.status)
        assertEquals(PoloPayloadType.NONE, badSecret.payloadType)
        assertFalse(badSecret.status == 200)
    }

    @Test
    fun decodeSkipsUnknownValidWireTypesAndRejectsInvalidWireTypes() {
        // PingRequest containing unknown fields of wire types 0, 1 (64-bit), 2 (LD), 5 (32-bit)
        // both inside outer RemoteMessage and inside RemotePingRequest
        val pingWithUnknowns = buildProto {
            rawTag(77, 0); rawVarint(12345)
            rawTag(78, 1); rawFixed64(0x0102030405060708L)
            rawTag(79, 5); rawFixed32(0x11223344)
            ldField(99, byteArrayOf(0x01, 0x02, 0x03))
            ldField(8, buildProto {
                rawTag(5, 1); rawFixed64(-1L)
                varintField(1, 777)
                rawTag(6, 5); rawFixed32(0x7F000001)
                rawTag(7, 2); rawVarint(2); rawBytes(byteArrayOf(0xAA.toByte(), 0xBB.toByte()))
                varintField(2, 888)
            })
        }
        assertEquals(
            TvRemoteEvent.RemotePingRequest(val1 = 777, val2 = 888),
            ProtoWire.decodeRemoteMessage(pingWithUnknowns)
        )

        // Top-level message with only unknown fields returns Unknown rather than throwing
        val unknownOnly = buildProto {
            rawTag(200, 0); rawVarint(1)
            rawTag(201, 2); rawVarint(3); rawBytes(byteArrayOf(1, 2, 3))
        }
        assertTrue(ProtoWire.decodeRemoteMessage(unknownOnly) is TvRemoteEvent.Unknown)

        // PoloOuter skips unknown fields cleanly
        val poloWithUnknowns = buildProto {
            varintField(1, 2)
            rawTag(55, 1); rawFixed64(99L)
            varintField(2, 200)
            rawTag(56, 5); rawFixed32(42)
            ldField(31, ByteArray(0))
        }
        val poloDecoded = ProtoWire.decodeOuterMessage(poloWithUnknowns)
        assertEquals(200, poloDecoded.status)
        assertEquals(PoloPayloadType.CONFIGURATION_ACK, poloDecoded.payloadType)

        // Invalid wire types 3, 4, 6, 7 must throw IOException
        for (badWireType in listOf(3, 4, 6, 7)) {
            val badRemote = buildProto { rawTag(12, badWireType) }
            try {
                ProtoWire.decodeRemoteMessage(badRemote)
                fail("Expected IOException for RemoteMessage wire type $badWireType")
            } catch (_: IOException) {
                // expected
            }

            val badPolo = buildProto { rawTag(12, badWireType) }
            try {
                ProtoWire.decodeOuterMessage(badPolo)
                fail("Expected IOException for PoloOuter wire type $badWireType")
            } catch (_: IOException) {
                // expected
            }
        }
    }

    private class TestProtoBuilder {
        private val out = ByteArrayOutputStream()

        fun varintField(field: Int, value: Int) {
            rawTag(field, 0)
            rawVarint(value.toLong() and 0xFFFFFFFFL)
        }

        fun stringField(field: Int, text: String) {
            ldField(field, text.toByteArray(Charsets.UTF_8))
        }

        fun ldField(field: Int, payload: ByteArray) {
            rawTag(field, 2)
            rawVarint(payload.size.toLong())
            out.write(payload)
        }

        fun rawTag(field: Int, wireType: Int) {
            rawVarint(((field shl 3) or wireType).toLong())
        }

        fun rawVarint(value: Long) {
            var v = value
            while (true) {
                if ((v and 0x7FL.inv()) == 0L) {
                    out.write(v.toInt())
                    return
                }
                out.write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
        }

        fun rawFixed32(value: Int) {
            for (shift in 0..24 step 8) {
                out.write((value ushr shift) and 0xFF)
            }
        }

        fun rawFixed64(value: Long) {
            for (shift in 0..56 step 8) {
                out.write(((value ushr shift) and 0xFFL).toInt())
            }
        }

        fun rawBytes(bytes: ByteArray) {
            out.write(bytes)
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private fun buildProto(block: TestProtoBuilder.() -> Unit): ByteArray =
        TestProtoBuilder().apply(block).toByteArray()
}
