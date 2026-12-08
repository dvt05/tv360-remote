package com.tv360.bridge

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class BridgeConfigTest {

    @Test
    fun normalizeMigratedPinGeneratesSixDigitsForInvalidInputsAndPreservesValidPins() {
        val sixDigits = Regex("^\\d{6}$")

        val fromEmpty = BridgeConfig.normalizeMigratedPin("")
        val fromBlank = BridgeConfig.normalizeMigratedPin("   ")
        val fromShort = BridgeConfig.normalizeMigratedPin("123")
        val fromShortPadded = BridgeConfig.normalizeMigratedPin("  12  ")
        val fromNull = BridgeConfig.normalizeMigratedPin(null)

        assertTrue("Expected 6-digit PIN from empty, got '$fromEmpty'", sixDigits.matches(fromEmpty))
        assertTrue("Expected 6-digit PIN from blank, got '$fromBlank'", sixDigits.matches(fromBlank))
        assertTrue("Expected 6-digit PIN from '123', got '$fromShort'", sixDigits.matches(fromShort))
        assertTrue("Expected 6-digit PIN from '  12  ', got '$fromShortPadded'", sixDigits.matches(fromShortPadded))
        assertTrue("Expected 6-digit PIN from null, got '$fromNull'", sixDigits.matches(fromNull))

        assertEquals("654321", BridgeConfig.normalizeMigratedPin("654321"))
        assertEquals("654321", BridgeConfig.normalizeMigratedPin("  654321  "))
        assertEquals("1234", BridgeConfig.normalizeMigratedPin("1234"))
    }

    @Test
    fun extractBestTitlePrefersFocusedFiltersShortAndBlankCollapsesWhitespaceAndCapsAt80() {
        assertEquals("", TvAccessibilityService.extractBestTitle(emptyList()))
        assertEquals(
            "",
            TvAccessibilityService.extractBestTitle(
                listOf("" to true, "   " to true, "A" to true, " 1 " to false)
            )
        )

        // Prefers focused/selected node over earlier unfocused text, and collapses whitespace
        assertEquals(
            "Thời sự VTV1",
            TvAccessibilityService.extractBestTitle(
                listOf(
                    "Trang chủ" to false,
                    "  Thời   sự\n\tVTV1  " to true,
                    "Cài đặt" to false
                )
            )
        )

        // Skips focused candidate that is < 2 chars and falls back to valid candidate
        assertEquals(
            "Kênh TV360",
            TvAccessibilityService.extractBestTitle(
                listOf(
                    "X" to true,
                    "  Kênh   TV360 " to false
                )
            )
        )

        // Falls back to first valid candidate when none are focused/selected
        assertEquals(
            "Danh sách kênh",
            TvAccessibilityService.extractBestTitle(
                listOf(
                    "1" to false,
                    "Danh sách kênh" to false,
                    "VTV3" to false
                )
            )
        )

        // Caps title length at <= 80 characters
        val longTitle = "A".repeat(120)
        val capped = TvAccessibilityService.extractBestTitle(listOf(longTitle to true))
        assertEquals(80, capped.length)
        assertEquals("A".repeat(80), capped)

        // Collapses excessive whitespace before capping at <= 80 characters without trailing space
        val paddedLong = "   " + "word   ".repeat(20)
        val cappedPadded = TvAccessibilityService.extractBestTitle(listOf(paddedLong to false))
        assertTrue("Expected <= 80 chars, got ${cappedPadded.length}", cappedPadded.length <= 80)
        assertFalse(cappedPadded.endsWith(" "))
        assertFalse(cappedPadded.contains("  "))
    }

    @Test
    fun bridgeStateStoreLogIsThreadSafeAcross16ConcurrentThreadsAndCapsAt30Entries() {
        val threads = 16
        val logsPerThread = 25
        val pool = Executors.newFixedThreadPool(threads)
        val startGate = CountDownLatch(1)
        val linePattern = Regex("^\\[\\d{2}:\\d{2}:\\d{2}\\] .+$")

        try {
            val futures = (0 until threads).map { t ->
                pool.submit(Callable {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 0 until logsPerThread) {
                        BridgeStateStore.log("thread-$t-msg-$i")
                        if (i % 5 == 0) {
                            BridgeStateStore.update { cur ->
                                cur.copy(screenTitle = "screen-$t-$i")
                            }
                        }
                    }
                })
            }
            startGate.countDown()
            for (f in futures) {
                f.get(10, TimeUnit.SECONDS)
            }

            val st = BridgeStateStore.state.value
            assertTrue("Expected <= 30 logs, got ${st.logs.size}", st.logs.size <= 30)
            assertEquals(30, st.logs.size)
            assertTrue(st.logs.all { linePattern.matches(it) })

            // Verify new BridgeUiState v2 fields exist with expected defaults
            val fresh = BridgeUiState()
            assertFalse(fresh.remoteV2Ready)
            assertEquals("unpaired", fresh.pairingState)
            assertFalse(fresh.batteryUnrestricted)
            assertEquals("", fresh.screenTitle)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun mqttVarIntHeaderRejectsMalformed5ByteVarIntAndOversizedPackets() {
        // Too short
        assertEquals(
            MqttWsClient.FrameParseState.INCOMPLETE,
            MqttWsClient.inspectPacketHeader(byteArrayOf(0x30)).state
        )

        // Incomplete legitimate 3-byte VarInt (waiting for final byte)
        assertEquals(
            MqttWsClient.FrameParseState.INCOMPLETE,
            MqttWsClient.inspectPacketHeader(byteArrayOf(0x30, 0x80.toByte(), 0x80.toByte())).state
        )

        // Malformed 5-byte packet: all 4 VarInt bytes have continuation bit 0x80 set
        assertEquals(
            MqttWsClient.FrameParseState.MALFORMED,
            MqttWsClient.inspectPacketHeader(
                byteArrayOf(0x30, 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte())
            ).state
        )
        assertEquals(
            MqttWsClient.FrameParseState.MALFORMED,
            MqttWsClient.inspectPacketHeader(
                byteArrayOf(0x30, 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x01)
            ).state
        )

        // Oversized packet exceeding MAX_PACKET_BODY_BYTES (1_048_576)
        assertEquals(
            MqttWsClient.FrameParseState.MALFORMED,
            MqttWsClient.inspectPacketHeader(
                byteArrayOf(0x30, 0x80.toByte(), 0x89.toByte(), 0x7A)
            ).state
        )

        // Valid CONNACK frame: [0x20, 0x02, 0x00, 0x00]
        val ready = MqttWsClient.inspectPacketHeader(byteArrayOf(0x20, 0x02, 0x00, 0x00))
        assertEquals(MqttWsClient.FrameParseState.READY, ready.state)
        assertEquals(2, ready.payloadOffset)
        assertEquals(2, ready.remainingLength)

        // Valid partial PUBLISH waiting for remaining payload bytes
        val partial = MqttWsClient.inspectPacketHeader(byteArrayOf(0x30, 0x0A, 0x00, 0x01))
        assertEquals(MqttWsClient.FrameParseState.INCOMPLETE, partial.state)
        assertEquals(2, partial.payloadOffset)
        assertEquals(10, partial.remainingLength)
    }

    @Test
    fun directBootLoadAndCeToDeMigrationUpgradeEmptyLegacyPinSafely() {
        val dePrefs = InMemorySharedPreferences()
        val cePrefs = InMemorySharedPreferences().apply {
            edit()
                .putString("roomId", "TV360-8888")
                .putString("pin", "")
                .putString("brokerUrl", "wss://hivemq.example:8884/mqtt")
                .putString("username", "boxuser")
                .putString("password", "secret123")
                .putBoolean("autoStart", false)
                .apply()
        }

        // 1. Direct Boot before unlock: must NOT touch CE (would crash on locked storage)
        val lockedConfig = BridgeConfig.loadFromPrefs(
            dePrefs = dePrefs,
            cePrefsProvider = { throw IllegalStateException("CE storage is locked") },
            isUserUnlocked = false
        )
        assertTrue(lockedConfig.roomId.startsWith("tv360-"))
        assertTrue(lockedConfig.pin.length >= MIN_PIN_LENGTH)
        assertFalse(dePrefs.getBoolean("migrated_de_v2", false))

        // 2. Once user unlocks: legacy CE prefs migrate into DE prefs and empty PIN becomes 6 digits
        val migratedConfig = BridgeConfig.loadFromPrefs(
            dePrefs = dePrefs,
            cePrefsProvider = { cePrefs },
            isUserUnlocked = true
        )
        assertEquals("tv360-8888", migratedConfig.roomId)
        assertTrue(Regex("^\\d{6}$").matches(migratedConfig.pin))
        assertEquals("wss://hivemq.example:8884/mqtt", migratedConfig.brokerUrl)
        assertEquals("boxuser", migratedConfig.username)
        assertEquals("secret123", migratedConfig.password)
        assertFalse(migratedConfig.autoStart)
        assertTrue(dePrefs.getBoolean("migrated_de_v2", false))

        // 3. One-time marker prevents subsequent CE mutations from overwriting DE
        cePrefs.edit().putString("roomId", "tv360-0000").putString("pin", "999999").apply()
        val reloaded = BridgeConfig.loadFromPrefs(
            dePrefs = dePrefs,
            cePrefsProvider = { cePrefs },
            isUserUnlocked = true
        )
        assertEquals("tv360-8888", reloaded.roomId)
        assertEquals(migratedConfig.pin, reloaded.pin)

        // 4. Saving short/blank PIN always normalizes so load never returns PIN < 4 chars
        BridgeConfig.saveToPrefs(
            dePrefs,
            reloaded.copy(pin = "12")
        )
        val afterShortSave = BridgeConfig.loadFromPrefs(dePrefs, isUserUnlocked = true)
        assertTrue(Regex("^\\d{6}$").matches(afterShortSave.pin))

        // 5. Existing DE user data without migration marker is NOT overwritten by CE
        val existingDe = InMemorySharedPreferences().apply {
            edit()
                .putString("roomId", "tv360-5555")
                .putString("pin", "555555")
                .apply()
        }
        val preserved = BridgeConfig.loadFromPrefs(
            dePrefs = existingDe,
            cePrefsProvider = { cePrefs },
            isUserUnlocked = true
        )
        assertEquals("tv360-5555", preserved.roomId)
        assertEquals("555555", preserved.pin)
        assertTrue(existingDe.getBoolean("migrated_de_v2", false))
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(key: String?, defValue: String?): String? =
            if (key != null && data.containsKey(key)) data[key] as? String ?: defValue else defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            if (key != null && data.containsKey(key)) (data[key] as? Set<String>)?.toMutableSet() ?: defValues else defValues

        override fun getInt(key: String?, defValue: Int): Int =
            if (key != null && data.containsKey(key)) data[key] as? Int ?: defValue else defValue

        override fun getLong(key: String?, defValue: Long): Long =
            if (key != null && data.containsKey(key)) data[key] as? Long ?: defValue else defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            if (key != null && data.containsKey(key)) data[key] as? Float ?: defValue else defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            if (key != null && data.containsKey(key)) data[key] as? Boolean ?: defValue else defValue

        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = EditorImpl()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toSet()
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = REMOVE_SENTINEL
            }

            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true
            }

            override fun commit(): Boolean {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v === REMOVE_SENTINEL) data.remove(k) else data[k] = v
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }

        private companion object {
            val REMOVE_SENTINEL = Any()
        }
    }
}
