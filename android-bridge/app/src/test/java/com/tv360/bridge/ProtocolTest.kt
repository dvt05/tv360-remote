package com.tv360.bridge

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ProtocolTest {

    private companion object {
        const val ROOM_ID = "tv360-4829"
        const val PIN = "123456"
        const val NOW_MS = 1765180000000L
        const val PINNED_VN_VECTOR_HEX = "9984c502a054cc4c31276624ab813232"
    }

    private fun makeSignedCommand(
        id: String = "cmd-1",
        ts: Long = NOW_MS,
        type: String,
        roomId: String = ROOM_ID,
        pin: String = PIN,
        configure: JSONObject.() -> Unit = {}
    ): JSONObject {
        return JSONObject().apply {
            put("v", COMMAND_SCHEMA_VERSION)
            put("id", id)
            put("ts", ts)
            put("type", type)
            configure()
            put("sig", Protocol.signCommand(this, roomId, pin))
        }
    }

    @Test
    fun hmacSha256HexMatchesRfc4231AndEdgeKeys() {
        // RFC 4231 Test Case 1
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            Protocol.hmacSha256Hex("\u000b".repeat(20), "Hi There")
        )

        // RFC 4231 Test Case 2
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            Protocol.hmacSha256Hex("Jefe", "what do ya want for nothing?")
        )

        // Key > 64-byte SHA-256 block size
        assertEquals(
            "a039d3ff91d87fd74420131f94ca526cc6580bf388e2797af1e9e827f87b0dbe",
            Protocol.hmacSha256Hex("k".repeat(131), "Test using larger than block-size key - TV360 v2")
        )

        // Empty key (must not throw SecretKeySpec IllegalArgumentException)
        assertEquals(
            "5f576a8d68fe4fb7eb823227246353c0870c3b0e878997341db1226b4bd88d61",
            Protocol.hmacSha256Hex("", "msg")
        )
    }

    @Test
    fun signCommandMatchesPinnedVietnameseUtf8VectorFromProtocolJs() {
        val cmd = JSONObject().apply {
            put("v", 2)
            put("id", "cmd-vn-1")
            put("ts", 1765180000000L)
            put("type", "YOUTUBE")
            put("input", "Thời sự VTV1 hôm nay")
            put("mode", "autoplay")
        }

        assertEquals("Thời sự VTV1 hôm nay|autoplay", Protocol.buildCanonicalArgs(cmd))
        val sig = Protocol.signCommand(cmd, ROOM_ID, PIN)
        assertEquals(32, sig.length)
        assertEquals(PINNED_VN_VECTOR_HEX, sig)

        cmd.put("sig", sig)
        assertTrue(Protocol.verifyCommand(cmd, ROOM_ID, PIN, nowMs = NOW_MS).ok)

        // Uppercase hex signature is accepted via normalized constant-time compare
        val upperCmd = JSONObject(cmd.toString()).apply {
            put("sig", sig.uppercase(Locale.US))
        }
        assertTrue(Protocol.verifyCommand(upperCmd, ROOM_ID, PIN, nowMs = NOW_MS).ok)
    }

    @Test
    fun signCommandNormalizesRoomIdIdenticallyToProtocolJs() {
        val cmd = JSONObject().apply {
            put("v", 2)
            put("id", "cmd-r")
            put("ts", NOW_MS)
            put("type", "PING")
        }
        val sig = Protocol.signCommand(cmd, " TV360-4829! ", " 123456 ")
        assertEquals("761b452603ce8a8f803493b39b9f56fd", sig)

        cmd.put("sig", sig)
        assertTrue(Protocol.verifyCommand(cmd, "tv360-4829", "123456", nowMs = NOW_MS).ok)
    }

    @Test
    fun buildCanonicalArgsHandlesOptionalBooleansNumericKeycodeAndFallbacks() {
        assertEquals(
            "DPAD_CENTER|23",
            Protocol.buildCanonicalArgs(
                JSONObject().put("type", "KEY").put("key", "DPAD_CENTER").put("keycode", 23)
            )
        )
        assertEquals(
            "DPAD_CENTER|",
            Protocol.buildCanonicalArgs(
                JSONObject().put("type", "KEY").put("key", "DPAD_CENTER")
            )
        )
        assertEquals(
            "5|0|0",
            Protocol.buildCanonicalArgs(JSONObject().put("type", "CHANNEL").put("number", "5"))
        )
        assertEquals(
            "5|1|0",
            Protocol.buildCanonicalArgs(
                JSONObject()
                    .put("type", "CHANNEL")
                    .put("number", "5")
                    .put("ensureApp", true)
                    .put("confirmOk", false)
            )
        )
        assertEquals(
            "VTV1|0",
            Protocol.buildCanonicalArgs(JSONObject().put("type", "TEXT").put("text", "VTV1"))
        )
        assertEquals(
            "VTV1|1",
            Protocol.buildCanonicalArgs(
                JSONObject().put("type", "TEXT").put("text", "VTV1").put("submit", true)
            )
        )
        assertEquals(
            "com.viettel.tv360.tv|com.viettel.tv360,vn.viettel.tv360",
            Protocol.buildCanonicalArgs(
                JSONObject()
                    .put("type", "APP")
                    .put("packageName", "com.viettel.tv360.tv")
                    .put(
                        "fallbackPackages",
                        JSONArray().apply {
                            put("com.viettel.tv360")
                            put("vn.viettel.tv360")
                        }
                    )
            )
        )
        assertEquals(
            "com.viettel.tv360.tv|",
            Protocol.buildCanonicalArgs(
                JSONObject().put("type", "APP").put("packageName", "com.viettel.tv360.tv")
            )
        )
    }

    @Test
    fun verifyCommandAcceptsAllNineTypesAndRejectsTampering() {
        val validCommands = listOf(
            makeSignedCommand(id = "c1", type = "PING"),
            makeSignedCommand(id = "c2", type = "KEY") {
                put("key", "DPAD_CENTER")
                put("keycode", 23)
            },
            makeSignedCommand(id = "c3", type = "CHANNEL") {
                put("number", "1")
                put("ensureApp", true)
                put("confirmOk", false)
            },
            makeSignedCommand(id = "c4", type = "APP") {
                put("packageName", "com.viettel.tv360.tv")
                put("fallbackPackages", JSONArray().apply { put("com.viettel.tv360") })
            },
            makeSignedCommand(id = "c5", type = "YOUTUBE") {
                put("input", "https://www.youtube.com/@vtv24/live")
                put("mode", "autoplay")
            },
            makeSignedCommand(id = "c6", type = "TEXT") {
                put("text", "Thời sự")
                put("submit", true)
            },
            makeSignedCommand(id = "c7", type = "PAIR_TV_START"),
            makeSignedCommand(id = "c8", type = "PAIR_TV_FINISH") {
                put("code", "A1B2C3")
            },
            makeSignedCommand(id = "c9", type = "PAIR_TV_CANCEL")
        )

        for (cmd in validCommands) {
            val res = Protocol.verifyCommand(cmd, ROOM_ID, PIN, nowMs = NOW_MS)
            assertTrue("Expected ${cmd.optString("type")} to verify, got: ${res.error}", res.ok)
        }

        val tamperedCases = listOf<Pair<String, JSONObject>>(
            "KEY.keycode" to makeSignedCommand(type = "KEY") {
                put("key", "DPAD_UP")
                put("keycode", 19)
            }.apply { put("keycode", 20) },
            "KEY.key" to makeSignedCommand(type = "KEY") {
                put("key", "DPAD_UP")
                put("keycode", 19)
            }.apply { put("key", "DPAD_DOWN") },
            "YOUTUBE.input" to makeSignedCommand(type = "YOUTUBE") {
                put("input", "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
                put("mode", "autoplay")
            }.apply { put("input", "https://www.youtube.com/watch?v=dQw4w9WgXcR") },
            "YOUTUBE.mode" to makeSignedCommand(type = "YOUTUBE") {
                put("input", "Thời sự")
                put("mode", "autoplay")
            }.apply { put("mode", "browse") },
            "CHANNEL.number" to makeSignedCommand(type = "CHANNEL") {
                put("number", "1")
                put("ensureApp", true)
                put("confirmOk", false)
            }.apply { put("number", "2") },
            "CHANNEL.ensureApp" to makeSignedCommand(type = "CHANNEL") {
                put("number", "1")
                put("ensureApp", true)
                put("confirmOk", false)
            }.apply { put("ensureApp", false) },
            "CHANNEL.confirmOk" to makeSignedCommand(type = "CHANNEL") {
                put("number", "1")
                put("ensureApp", true)
                put("confirmOk", false)
            }.apply { put("confirmOk", true) },
            "APP.packageName" to makeSignedCommand(type = "APP") {
                put("packageName", "com.viettel.tv360.tv")
                put("fallbackPackages", JSONArray().apply { put("com.viettel.tv360") })
            }.apply { put("packageName", "com.viettel.tv360.tw") },
            "APP.fallbackPackages" to makeSignedCommand(type = "APP") {
                put("packageName", "com.viettel.tv360.tv")
                put("fallbackPackages", JSONArray().apply { put("com.viettel.tv360") })
            }.apply { put("fallbackPackages", JSONArray().apply { put("com.evil.app") }) },
            "TEXT.text" to makeSignedCommand(type = "TEXT") {
                put("text", "VTV1")
                put("submit", true)
            }.apply { put("text", "VTV2") },
            "TEXT.submit" to makeSignedCommand(type = "TEXT") {
                put("text", "VTV1")
                put("submit", true)
            }.apply { put("submit", false) },
            "PAIR_TV_FINISH.code" to makeSignedCommand(type = "PAIR_TV_FINISH") {
                put("code", "A1B2C3")
            }.apply { put("code", "A1B2C4") }
        )

        for ((label, tampered) in tamperedCases) {
            val res = Protocol.verifyCommand(tampered, ROOM_ID, PIN, nowMs = NOW_MS)
            assertFalse("Tampered $label must fail", res.ok)
        }

        // Wrong roomId, wrong PIN, malformed sig
        val valid = makeSignedCommand(type = "PING")
        assertFalse(Protocol.verifyCommand(valid, "tv360-9999", PIN, nowMs = NOW_MS).ok)
        assertFalse(Protocol.verifyCommand(valid, ROOM_ID, "654321", nowMs = NOW_MS).ok)

        val shortSig = JSONObject(valid.toString()).put("sig", "deadbeef")
        assertFalse(Protocol.verifyCommand(shortSig, ROOM_ID, PIN, nowMs = NOW_MS).ok)

        val nonHexSig = JSONObject(valid.toString()).put("sig", "g".repeat(32))
        assertFalse(Protocol.verifyCommand(nonHexSig, ROOM_ID, PIN, nowMs = NOW_MS).ok)
    }

    @Test
    fun verifyCommandRejectsInvalidVersionShortPinEmptyRoomIdAndClockSkew() {
        // v != 2 rejected with Web Remote reload guidance
        val v1Cmd = JSONObject().apply {
            put("v", 1)
            put("id", "cmd-v1")
            put("ts", NOW_MS)
            put("type", "PING")
            put("sig", Protocol.signCommand(this, ROOM_ID, PIN))
        }
        val v1Res = Protocol.verifyCommand(v1Cmd, ROOM_ID, PIN, nowMs = NOW_MS)
        assertFalse(v1Res.ok)
        assertTrue(
            "Expected reload guidance in error, got: ${v1Res.error}",
            v1Res.error.contains("Web Remote")
        )

        // String "2" for v must be rejected strictly
        val strVersionCmd = makeSignedCommand(type = "PING").apply { put("v", "2") }
        assertFalse(Protocol.verifyCommand(strVersionCmd, ROOM_ID, PIN, nowMs = NOW_MS).ok)

        // PIN < 4 chars rejected in both signCommand and verifyCommand
        val unsignedPing = JSONObject().put("v", 2).put("id", "cmd-pin").put("ts", NOW_MS).put("type", "PING")
        assertEquals("", Protocol.signCommand(unsignedPing, ROOM_ID, ""))
        assertEquals("", Protocol.signCommand(unsignedPing, ROOM_ID, "123"))
        assertEquals("", Protocol.signCommand(unsignedPing, ROOM_ID, "  123  "))

        val fakeSigPing = JSONObject(unsignedPing.toString()).put("sig", "0".repeat(32))
        assertFalse(Protocol.verifyCommand(fakeSigPing, ROOM_ID, "", nowMs = NOW_MS).ok)
        assertFalse(Protocol.verifyCommand(fakeSigPing, ROOM_ID, "123", nowMs = NOW_MS).ok)

        // Empty or sanitized-to-empty roomId rejected
        assertEquals("", Protocol.signCommand(unsignedPing, "", PIN))
        assertEquals("", Protocol.signCommand(unsignedPing, "!!!", PIN))
        assertFalse(Protocol.verifyCommand(fakeSigPing, "", PIN, nowMs = NOW_MS).ok)
        assertFalse(Protocol.verifyCommand(fakeSigPing, "!!!", PIN, nowMs = NOW_MS).ok)

        // Clock skew boundary: +/-120_000L accepted, +/-120_001L and Long.MIN_VALUE wrap-around rejected
        val fresh = makeSignedCommand(id = "cmd-skew", ts = NOW_MS, type = "PING")
        assertTrue(Protocol.verifyCommand(fresh, ROOM_ID, PIN, nowMs = NOW_MS + 120_000L).ok)
        assertTrue(Protocol.verifyCommand(fresh, ROOM_ID, PIN, nowMs = NOW_MS - 120_000L).ok)
        assertFalse(Protocol.verifyCommand(fresh, ROOM_ID, PIN, nowMs = NOW_MS + 120_001L).ok)
        assertFalse(Protocol.verifyCommand(fresh, ROOM_ID, PIN, nowMs = NOW_MS - 120_001L).ok)

        val minTsCmd = makeSignedCommand(id = "cmd-min-ts", ts = Long.MIN_VALUE, type = "PING")
        assertFalse(Protocol.verifyCommand(minTsCmd, ROOM_ID, PIN, nowMs = 0L).ok)
        assertFalse(Protocol.verifyCommand(minTsCmd, ROOM_ID, PIN, nowMs = Long.MAX_VALUE).ok)
        val maxTsCmd = makeSignedCommand(id = "cmd-max-ts", ts = Long.MAX_VALUE, type = "PING")
        assertFalse(Protocol.verifyCommand(maxTsCmd, ROOM_ID, PIN, nowMs = -1L).ok)

        // Invalid ts types rejected
        val badTsValues = listOf<Any>(JSONObject.NULL, "", false, "not-a-number")
        for (badTs in badTsValues) {
            val badTsCmd = JSONObject().apply {
                put("v", 2)
                put("id", "cmd-bad-ts")
                put("ts", badTs)
                put("type", "PING")
                put("sig", Protocol.signCommand(this, ROOM_ID, PIN))
            }
            assertFalse(Protocol.verifyCommand(badTsCmd, ROOM_ID, PIN, nowMs = 0L).ok)
        }
    }

    @Test
    fun replayProtectionRejectsDuplicatesAvoidsPoisoningAndHonorsTtlAndMaxSize() {
        val cache = ReplayCache(maxSize = 200, ttlMs = 180_000L)

        // Forged command with invalid sig must NOT poison replay cache for genuine cmd with same id
        val forged = JSONObject().apply {
            put("v", 2)
            put("id", "cmd-replay-1")
            put("ts", NOW_MS)
            put("type", "PING")
            put("sig", "0".repeat(32))
        }
        assertFalse(Protocol.verifyCommand(forged, ROOM_ID, PIN, cache, NOW_MS).ok)

        val genuine = makeSignedCommand(id = "cmd-replay-1", ts = NOW_MS, type = "PING")
        assertTrue(Protocol.verifyCommand(genuine, ROOM_ID, PIN, cache, NOW_MS).ok)
        assertFalse(Protocol.verifyCommand(genuine, ROOM_ID, PIN, cache, NOW_MS + 5_000L).ok)

        // Direct ReplayCache maxSize eviction & TTL expiry behavior
        val smallCache = ReplayCache(maxSize = 2, ttlMs = 5_000L)
        assertFalse(smallCache.checkAndRecord("", 1000L))
        assertFalse(smallCache.checkAndRecord("   ", 1000L))
        assertTrue(smallCache.checkAndRecord("a", 1000L))
        assertFalse(smallCache.checkAndRecord("a", 2000L))
        assertTrue(smallCache.checkAndRecord("b", 3000L))
        assertTrue(smallCache.checkAndRecord("c", 4000L)) // evicts 'a'
        assertTrue(smallCache.checkAndRecord("a", 4500L)) // 'a' was evicted; evicts 'b'
        assertFalse(smallCache.checkAndRecord("c", 9000L)) // 9000 - 4000 == 5000 (not > ttl)
        assertTrue(smallCache.checkAndRecord("c", 9500L)) // 9500 - 4000 > 5000 (expired)
    }

    @Test
    fun replayCacheIsThreadSafeUnderConcurrentSubmissions() {
        val cache = ReplayCache(maxSize = 200, ttlMs = 180_000L)
        val threads = 12
        val pool = Executors.newFixedThreadPool(threads)
        val gate = CountDownLatch(1)
        try {
            val futures = (0 until threads).map {
                pool.submit(Callable {
                    gate.await(5, TimeUnit.SECONDS)
                    cache.checkAndRecord("shared-cmd-id", NOW_MS)
                })
            }
            gate.countDown()
            val acceptedCount = futures.count { it.get(5, TimeUnit.SECONDS) == true }
            assertEquals(1, acceptedCount)
        } finally {
            pool.shutdownNow()
        }
    }
}
