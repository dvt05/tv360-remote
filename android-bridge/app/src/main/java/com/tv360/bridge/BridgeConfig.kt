package com.tv360.bridge

import android.content.Context
import android.content.SharedPreferences
import android.os.UserManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.security.SecureRandom
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class BridgeConfig(
    val brokerUrl: String,
    val username: String,
    val password: String,
    val roomId: String,
    val pin: String,
    val autoStart: Boolean
) {
    val cmdTopic: String get() = "tv360/v1/$roomId/cmd"
    val stateTopic: String get() = "tv360/v1/$roomId/state"
    val ackTopic: String get() = "tv360/v1/$roomId/ack"

    companion object {
        const val DEFAULT_BROKER = "wss://broker.emqx.io:8084/mqtt"
        private const val PREFS_NAME = "tv360_bridge_prefs"
        private const val KEY_MIGRATED_DE = "migrated_de_v2"
        private const val KEY_AUTO_LOCKED_DE = "auto_generated_locked_v2"
        private val random = SecureRandom()

        fun storageContext(context: Context): Context = context.createDeviceProtectedStorageContext()

        fun sanitizeRoomId(raw: String): String {
            val cleaned = raw.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9_-]"), "")
            return cleaned.ifEmpty { generateShortRoomId() }
        }

        fun generateShortRoomId(): String {
            val num = 1000 + random.nextInt(9000)
            return "tv360-$num"
        }

        fun generatePin(): String {
            return String.format(Locale.US, "%06d", random.nextInt(1_000_000))
        }

        fun normalizeMigratedPin(rawPin: String?): String {
            val trimmed = rawPin?.trim().orEmpty()
            return if (trimmed.length >= MIN_PIN_LENGTH) trimmed else generatePin()
        }

        @Synchronized
        fun load(context: Context): BridgeConfig {
            val deContext = storageContext(context)
            val dePrefs = deContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val ceContext = if (!context.isDeviceProtectedStorage) {
                context
            } else {
                context.applicationContext?.takeUnless { it.isDeviceProtectedStorage }
            }
            return loadFromPrefs(
                dePrefs = dePrefs,
                cePrefsProvider = ceContext?.let { ctx ->
                    { ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
                },
                isUserUnlocked = isUserUnlockedSafely(context)
            )
        }

        @Synchronized
        fun save(context: Context, config: BridgeConfig) {
            val dePrefs = storageContext(context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            saveToPrefs(dePrefs, config)
        }

        internal fun loadFromPrefs(
            dePrefs: SharedPreferences,
            cePrefsProvider: (() -> SharedPreferences)? = null,
            isUserUnlocked: Boolean = false
        ): BridgeConfig {
            migrateCeToDeIfNeeded(dePrefs, cePrefsProvider, isUserUnlocked)

            var roomId = dePrefs.getString("roomId", null)
            val rawPin = dePrefs.getString("pin", null)
            val editor = dePrefs.edit()
            var needsWrite = false

            if (roomId.isNullOrBlank()) {
                roomId = generateShortRoomId()
                editor.putString("roomId", roomId)
                needsWrite = true
            }

            val pin = normalizeMigratedPin(rawPin)
            if (rawPin == null || rawPin != pin) {
                editor.putString("pin", pin)
                needsWrite = true
            }

            if (needsWrite) {
                if (!isUserUnlocked && !dePrefs.getBoolean(KEY_MIGRATED_DE, false)) {
                    editor.putBoolean(KEY_AUTO_LOCKED_DE, true)
                }
                editor.apply()
            }

            return BridgeConfig(
                brokerUrl = dePrefs.getString("brokerUrl", DEFAULT_BROKER)?.trim()?.ifBlank { DEFAULT_BROKER }
                    ?: DEFAULT_BROKER,
                username = dePrefs.getString("username", "") ?: "",
                password = dePrefs.getString("password", "") ?: "",
                roomId = sanitizeRoomId(roomId),
                pin = pin,
                autoStart = dePrefs.getBoolean("autoStart", true)
            )
        }

        internal fun saveToPrefs(dePrefs: SharedPreferences, config: BridgeConfig) {
            dePrefs.edit()
                .putString("brokerUrl", config.brokerUrl.trim().ifBlank { DEFAULT_BROKER })
                .putString("username", config.username.trim())
                .putString("password", config.password)
                .putString("roomId", sanitizeRoomId(config.roomId))
                .putString("pin", normalizeMigratedPin(config.pin))
                .putBoolean("autoStart", config.autoStart)
                .remove(KEY_AUTO_LOCKED_DE)
                .putBoolean(KEY_MIGRATED_DE, true)
                .apply()
        }

        private fun migrateCeToDeIfNeeded(
            dePrefs: SharedPreferences,
            cePrefsProvider: (() -> SharedPreferences)?,
            isUserUnlocked: Boolean
        ) {
            if (!isUserUnlocked || dePrefs.getBoolean(KEY_MIGRATED_DE, false)) return

            val hasDeUserData = (dePrefs.contains("roomId") ||
                dePrefs.contains("pin") ||
                dePrefs.contains("brokerUrl")) &&
                !dePrefs.getBoolean(KEY_AUTO_LOCKED_DE, false)

            try {
                val cePrefs = cePrefsProvider?.invoke()
                val editor = dePrefs.edit()
                if (!hasDeUserData && cePrefs != null) {
                    val hasCeUserData = cePrefs.contains("roomId") ||
                        cePrefs.contains("pin") ||
                        cePrefs.contains("brokerUrl")
                    if (hasCeUserData) {
                        cePrefs.getString("brokerUrl", null)?.let {
                            editor.putString("brokerUrl", it.trim().ifBlank { DEFAULT_BROKER })
                        }
                        cePrefs.getString("username", null)?.let {
                            editor.putString("username", it.trim())
                        }
                        cePrefs.getString("password", null)?.let {
                            editor.putString("password", it)
                        }
                        cePrefs.getString("roomId", null)?.let {
                            editor.putString("roomId", sanitizeRoomId(it))
                        }
                        if (cePrefs.contains("pin")) {
                            editor.putString("pin", normalizeMigratedPin(cePrefs.getString("pin", null)))
                        } else {
                            editor.remove("pin")
                        }
                        if (cePrefs.contains("autoStart")) {
                            editor.putBoolean("autoStart", cePrefs.getBoolean("autoStart", true))
                        }
                    }
                }
                editor.remove(KEY_AUTO_LOCKED_DE)
                editor.putBoolean(KEY_MIGRATED_DE, true)
                editor.apply()
            } catch (_: Throwable) {
                // Direct Boot / CE chưa mở khóa — giữ nguyên an toàn, lần mở khóa sau sẽ thử lại
            }
        }

        private fun isUserUnlockedSafely(context: Context): Boolean {
            return try {
                val um = context.getSystemService(UserManager::class.java)
                    ?: (context.getSystemService(Context.USER_SERVICE) as? UserManager)
                um?.isUserUnlocked == true
            } catch (_: Throwable) {
                false
            }
        }
    }
}

data class BridgeUiState(
    val running: Boolean = false,
    val mqttStatus: String = "Chưa khởi chạy",
    val mqttConnected: Boolean = false,
    val remoteV2Ready: Boolean = false,
    val pairingState: String = "unpaired",
    val adbReady: Boolean = false,
    val overlayReady: Boolean = false,
    val accessibilityReady: Boolean = false,
    val batteryUnrestricted: Boolean = false,
    val screenTitle: String = "",
    val engineSummary: String = "Đang kiểm tra động cơ điều khiển...",
    val logs: List<String> = emptyList()
)

object BridgeStateStore {
    private val _state = MutableStateFlow(BridgeUiState())
    val state: StateFlow<BridgeUiState> = _state.asStateFlow()
    private val timeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    fun update(transform: (BridgeUiState) -> BridgeUiState) {
        _state.update(transform)
    }

    fun log(message: String) {
        val line = "[${LocalTime.now().format(timeFmt)}] $message"
        _state.update { cur ->
            val updated = (listOf(line) + cur.logs).take(30)
            cur.copy(logs = updated)
        }
    }
}
