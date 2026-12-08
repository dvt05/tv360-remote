package com.tv360.bridge

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.isFinite

const val COMMAND_SCHEMA_VERSION = 2
const val MIN_PIN_LENGTH = 4

private const val COMMAND_MAX_CLOCK_SKEW_MS = 120_000L
private const val SIG_HEX_LENGTH = 32
private const val HMAC_ALGORITHM = "HmacSHA256"
private const val HEX_CHARS = "0123456789abcdef"

data class VerifyResult(
    val ok: Boolean,
    val error: String = ""
)

/**
 * Bộ nhớ đệm chống phát lại lệnh MQTT trong cửa sổ [ttlMs] và giới hạn tối đa [maxSize] ID.
 */
class ReplayCache(
    private val maxSize: Int = 200,
    private val ttlMs: Long = 180_000L
) {
    private val seen = LinkedHashMap<String, Long>(16, 0.75f, false)

    /**
     * Kiểm tra [id] chưa xuất hiện trong cửa sổ [ttlMs] và ghi nhận vào cache.
     *
     * @return `true` nếu [id] hợp lệ và chưa từng thấy (đã ghi nhận);
     *         `false` nếu [id] rỗng/khoảng trắng hoặc đã tồn tại (replay).
     */
    @Synchronized
    fun checkAndRecord(id: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val iter = seen.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (nowMs - entry.value > ttlMs) {
                iter.remove()
            }
        }

        if (id.isBlank()) return false
        if (seen.containsKey(id)) return false

        if (maxSize > 0) {
            while (seen.size >= maxSize) {
                val oldest = seen.entries.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
            seen[id] = nowMs
        }
        return true
    }
}

/**
 * Xác thực lệnh MQTT Protocol v2 khớp byte-for-byte với `public/js/protocol.js`.
 */
object Protocol {

    private val ROOM_ID_DISALLOWED_REGEX = Regex("[^a-z0-9_-]")

    fun normalizeRoomId(roomId: String): String =
        roomId.trim().lowercase(Locale.US).replace(ROOM_ID_DISALLOWED_REGEX, "")

    fun hmacSha256Hex(key: String, message: String): String {
        val rawKeyBytes = key.toByteArray(Charsets.UTF_8)
        // RFC 2104 pads keys shorter than the 64-byte block with 0x00; SecretKeySpec rejects 0-length arrays.
        val keyBytes = if (rawKeyBytes.isEmpty()) ByteArray(64) else rawKeyBytes
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(keyBytes, HMAC_ALGORITHM))
        val digest = mac.doFinal(message.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xff
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0f])
            }
        }
    }

    fun buildCanonicalArgs(cmd: JSONObject): String {
        return when (cmd.optStringOrEmpty("type")) {
            "PING", "PAIR_TV_START", "PAIR_TV_CANCEL" -> ""
            "KEY" -> "${cmd.optStringOrEmpty("key")}|${cmd.optStringOrEmpty("keycode")}"
            "CHANNEL" -> "${cmd.optStringOrEmpty("number")}|${cmd.optBoolFlag("ensureApp")}|${cmd.optBoolFlag("confirmOk")}"
            "APP" -> "${cmd.optStringOrEmpty("packageName")}|${joinJsonArray(cmd.optJSONArray("fallbackPackages"))}"
            "YOUTUBE" -> "${cmd.optStringOrEmpty("input")}|${cmd.optStringOrEmpty("mode")}"
            "TEXT" -> "${cmd.optStringOrEmpty("text")}|${cmd.optBoolFlag("submit")}"
            "PAIR_TV_FINISH" -> cmd.optStringOrEmpty("code")
            else -> ""
        }
    }

    fun signCommand(cmd: JSONObject, roomId: String, pin: String): String {
        val cleanPin = pin.trim()
        val safeRoom = normalizeRoomId(roomId)
        if (safeRoom.isEmpty() || cleanPin.length < MIN_PIN_LENGTH) return ""

        val id = cmd.optStringOrEmpty("id")
        val ts = cmd.optStringOrEmpty("ts")
        val type = cmd.optStringOrEmpty("type")
        val canonical = "v$COMMAND_SCHEMA_VERSION|$id|$ts|$type|${buildCanonicalArgs(cmd)}"
        return hmacSha256Hex("$safeRoom:$cleanPin", canonical).take(SIG_HEX_LENGTH)
    }

    fun verifyCommand(
        cmd: JSONObject,
        roomId: String,
        pin: String,
        replayCache: ReplayCache? = null,
        nowMs: Long = System.currentTimeMillis()
    ): VerifyResult {
        if (!hasExactSchemaVersion(cmd)) {
            return VerifyResult(
                ok = false,
                error = "Phiên bản giao thức không khớp, hãy tải lại Web Remote"
            )
        }

        val safeRoom = normalizeRoomId(roomId)
        if (safeRoom.isEmpty()) {
            return VerifyResult(ok = false, error = "Room ID không hợp lệ")
        }

        val cleanPin = pin.trim()
        if (cleanPin.length < MIN_PIN_LENGTH) {
            return VerifyResult(ok = false, error = "Mã PIN phải có ít nhất $MIN_PIN_LENGTH ký tự")
        }

        val id = cmd.optNonBlankString("id")
        val type = cmd.optNonBlankString("type")
        val sig = cmd.optNonBlankString("sig")
        if (id == null || type == null || sig == null) {
            return VerifyResult(ok = false, error = "Thiếu trường xác thực trong gói lệnh")
        }

        val ts = parseTimestampMs(cmd)
            ?: return VerifyResult(ok = false, error = "Timestamp không hợp lệ")

        if (abs(nowMs - ts) > COMMAND_MAX_CLOCK_SKEW_MS) {
            return VerifyResult(ok = false, error = "Gói lệnh đã quá hạn (> 120s)")
        }

        if (!isValidHex32(sig)) {
            return VerifyResult(ok = false, error = "Sai chữ ký xác thực (kiểm tra lại Mã PIN)")
        }

        val expectedSig = signCommand(cmd, safeRoom, cleanPin)
        val providedBytes = sig.lowercase(Locale.US).toByteArray(Charsets.US_ASCII)
        val expectedBytes = expectedSig.toByteArray(Charsets.US_ASCII)
        if (expectedBytes.size != SIG_HEX_LENGTH || !MessageDigest.isEqual(providedBytes, expectedBytes)) {
            return VerifyResult(ok = false, error = "Sai chữ ký xác thực (kiểm tra lại Mã PIN)")
        }

        // Only record ID after HMAC passes so forged packets cannot poison the replay cache.
        if (replayCache != null && !replayCache.checkAndRecord(id, nowMs)) {
            return VerifyResult(ok = false, error = "Gói lệnh trùng lặp (replay)")
        }

        return VerifyResult(ok = true)
    }

    @Deprecated("Migrated to verifyCommand in Task 7")
    fun verifyCommandSignature(cmd: JSONObject, pin: String): Boolean = false

    private fun hasExactSchemaVersion(cmd: JSONObject): Boolean {
        if (!cmd.has("v") || cmd.isNull("v")) return false
        return when (val v = cmd.opt("v")) {
            is Int -> v == COMMAND_SCHEMA_VERSION
            is Long -> v == COMMAND_SCHEMA_VERSION.toLong()
            is Short -> v.toInt() == COMMAND_SCHEMA_VERSION
            is Byte -> v.toInt() == COMMAND_SCHEMA_VERSION
            is Double -> v == COMMAND_SCHEMA_VERSION.toDouble()
            is Float -> v == COMMAND_SCHEMA_VERSION.toFloat()
            else -> false
        }
    }

    private fun parseTimestampMs(cmd: JSONObject): Long? {
        if (!cmd.has("ts") || cmd.isNull("ts")) return null
        return when (val raw = cmd.opt("ts")) {
            is Long -> raw
            is Int -> raw.toLong()
            is Short -> raw.toLong()
            is Byte -> raw.toLong()
            is Double -> {
                if (raw.isFinite() && raw % 1.0 == 0.0 &&
                    raw >= -9_007_199_254_740_991.0 && raw <= 9_007_199_254_740_991.0
                ) {
                    raw.toLong()
                } else {
                    null
                }
            }
            is Float -> {
                if (raw.isFinite() && raw % 1.0f == 0.0f) raw.toLong() else null
            }
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) null else trimmed.toLongOrNull()
            }
            else -> null
        }
    }

    private fun isValidHex32(value: String): Boolean {
        if (value.length != SIG_HEX_LENGTH) return false
        for (i in 0 until value.length) {
            val c = value[i]
            val isHex = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
            if (!isHex) return false
        }
        return true
    }

    private fun JSONObject.optNonBlankString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key) as? String ?: return null
        return raw.takeIf { it.isNotBlank() }
    }

    private fun JSONObject.optStringOrEmpty(key: String): String {
        if (!has(key) || isNull(key)) return ""
        return when (val value = opt(key)) {
            null -> ""
            is Double -> formatWholeDoubleIfIntegral(value)
            is Float -> formatWholeDoubleIfIntegral(value.toDouble())
            else -> value.toString()
        }
    }

    private fun formatWholeDoubleIfIntegral(value: Double): String {
        return if (value.isFinite() && value % 1.0 == 0.0 &&
            value >= -9_007_199_254_740_991.0 && value <= 9_007_199_254_740_991.0
        ) {
            value.toLong().toString()
        } else {
            value.toString()
        }
    }

    private fun JSONObject.optBoolFlag(key: String): String =
        if (optBoolean(key, false)) "1" else "0"

    private fun joinJsonArray(arr: JSONArray?): String {
        if (arr == null || arr.length() == 0) return ""
        return buildString {
            for (i in 0 until arr.length()) {
                if (i > 0) append(',')
                if (!arr.isNull(i)) {
                    append(arr.opt(i)?.toString() ?: "")
                }
            }
        }
    }
}
