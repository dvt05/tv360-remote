package com.tv360.bridge

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.tv360.bridge.atvremote.AndroidTvRemoteClient
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import kotlin.math.roundToInt

data class ExecResult(
    val ok: Boolean,
    val detail: String = "",
    val error: String = ""
)

class CommandExecutor(
    private val context: Context,
    val remoteClient: AndroidTvRemoteClient,
    val adbClient: LocalAdbClient,
    private val youtubeResolver: YouTubeResolver = YouTubeResolver()
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    @Volatile
    private var lastAppLabel: String = "Viettel TV360"

    @Volatile
    private var lastChannelNumber: String = ""

    @Volatile
    private var lastChannelName: String = ""

    @Volatile
    private var lastYouTubeTitle: String = ""

    @Volatile
    private var remotePowerState: Boolean? = null

    @Volatile
    private var remoteVolumeLevel: Int = -1

    @Volatile
    private var remoteVolumeMax: Int = -1

    @Volatile
    private var remoteMuted: Boolean = false

    private val friendlyAppNames = mapOf(
        "com.viettel.tv360.tv" to "TV360",
        "com.viettel.tv360" to "TV360",
        "vn.viettel.tv360" to "TV360",
        "com.google.android.youtube.tv" to "YouTube",
        "com.google.android.youtube" to "YouTube",
        "com.vtv.vtvgo.tv" to "VTVgo",
        "vn.vtv.vtvgo" to "VTVgo",
        "com.netflix.ninja" to "Netflix",
        "com.netflix.mediaclient" to "Netflix",
        "com.android.tv.settings" to "Cài đặt",
        "com.android.settings" to "Cài đặt",
        "com.google.android.tvlauncher" to "Trang chủ Android TV",
        "com.google.android.leanbacklauncher" to "Trang chủ Android TV",
        "com.tv360.bridge" to "TV360 Bridge"
    )

    fun updateRemotePower(poweredOn: Boolean) {
        remotePowerState = poweredOn
    }

    fun updateRemoteVolume(level: Int, max: Int, muted: Boolean) {
        remoteVolumeLevel = level
        remoteVolumeMax = max
        remoteMuted = muted
    }

    fun clearRemoteTelemetry() {
        remotePowerState = null
        remoteVolumeMax = -1
    }

    fun isBatteryOptimizationIgnored(): Boolean {
        return try {
            powerManager.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Throwable) {
            false
        }
    }

    fun isOverlayPermissionGranted(): Boolean {
        return try {
            Settings.canDrawOverlays(context)
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun execute(cmd: JSONObject): ExecResult {
        return when (val type = cmd.optString("type", "")) {
            "PING" -> {
                remoteClient.triggerReconnectNow()
                adbClient.ensureConnected()
                ExecResult(ok = true, detail = "PONG")
            }
            "KEY" -> handleKey(cmd)
            "CHANNEL" -> handleChannel(cmd)
            "APP" -> handleApp(cmd)
            "YOUTUBE" -> handleYoutube(cmd)
            "TEXT" -> handleText(cmd)
            else -> ExecResult(ok = false, error = "Lệnh không hỗ trợ: $type")
        }
    }

    private fun handleKey(cmd: JSONObject): ExecResult {
        val key = cmd.optString("key", "")
        val keycode = cmd.optInt("keycode", -1)
        if (keycode !in 1..350) {
            return ExecResult(ok = false, error = "Keycode không hợp lệ: $keycode")
        }

        // Tầng 1: Android TV Remote v2 (cổng 6466 — bất tử sau mất điện, không cần ADB)
        if (remoteClient.isConnected && remoteClient.sendKey(keycode).isSuccess) {
            if (key == "WAKEUP") wakeScreenNative()
            updateLabelFromKey(key)
            return ExecResult(ok = true, detail = "Remote v2 phím $key ($keycode)")
        }

        // Tầng 2: ADB nội bộ (127.0.0.1:5555)
        val adbRes = adbClient.shell("input keyevent $keycode")
        if (adbRes.isSuccess) {
            if (key == "WAKEUP") wakeScreenNative()
            updateLabelFromKey(key)
            return ExecResult(ok = true, detail = "ADB keyevent $keycode ($key)")
        }

        // Tầng 3 & 4: Trợ năng toàn cục + API Hệ thống (AudioManager / WakeLock)
        return when (key) {
            "VOLUME_UP" -> {
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_RAISE,
                    AudioManager.FLAG_SHOW_UI
                )
                ExecResult(ok = true, detail = "AudioManager VOL+")
            }
            "VOLUME_DOWN" -> {
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI
                )
                ExecResult(ok = true, detail = "AudioManager VOL-")
            }
            "VOLUME_MUTE" -> {
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_TOGGLE_MUTE,
                    AudioManager.FLAG_SHOW_UI
                )
                ExecResult(ok = true, detail = "AudioManager MUTE")
            }
            "WAKEUP" -> {
                wakeScreenNative()
                ExecResult(ok = true, detail = "WakeLock đánh thức màn hình")
            }
            "HOME" -> {
                val acc = TvAccessibilityService.instance
                if (acc != null && acc.runGlobal(AccessibilityService.GLOBAL_ACTION_HOME)) {
                    lastAppLabel = "Trang chủ Android TV"
                    ExecResult(ok = true, detail = "Accessibility HOME")
                } else {
                    val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        context.startActivity(homeIntent)
                        lastAppLabel = "Trang chủ Android TV"
                        ExecResult(
                            ok = true,
                            detail = formatIntentLaunchDetail("Intent HOME", Build.VERSION.SDK_INT, isOverlayPermissionGranted())
                        )
                    } catch (e: Throwable) {
                        ExecResult(ok = false, error = "Không về được Trang chủ: ${e.message ?: "BAL bị chặn"}")
                    }
                }
            }
            "BACK" -> {
                val acc = TvAccessibilityService.instance
                if (acc != null && acc.runGlobal(AccessibilityService.GLOBAL_ACTION_BACK)) {
                    ExecResult(ok = true, detail = "Accessibility BACK")
                } else {
                    ExecResult(
                        ok = false,
                        error = "Cần ghép Remote v2, bật Trợ năng hoặc ADB trên Box để bấm Quay lại"
                    )
                }
            }
            "POWER" -> {
                val acc = TvAccessibilityService.instance
                if (!powerManager.isInteractive) {
                    wakeScreenNative()
                    ExecResult(ok = true, detail = "WakeLock bật màn hình")
                } else if (acc != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    acc.runGlobal(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                ) {
                    ExecResult(ok = true, detail = "Accessibility khóa màn hình")
                } else {
                    ExecResult(
                        ok = false,
                        error = "Cần ghép Remote v2 hoặc bật ADB trên Box để tắt nguồn từ xa"
                    )
                }
            }
            else -> ExecResult(
                ok = false,
                error = "Chưa ghép Remote v2 (6466) hoặc kết nối ADB (127.0.0.1:5555) để bấm phím $key"
            )
        }
    }

    private suspend fun handleChannel(cmd: JSONObject): ExecResult {
        val digits = cmd.optString("number", "").filter { it.isDigit() }
        if (digits.isEmpty() || digits.length > 5) {
            return ExecResult(ok = false, error = "Số kênh không hợp lệ")
        }
        val name = cmd.optString("name", "").trim()
        val ensureApp = cmd.optBoolean("ensureApp", true)
        val confirmOk = cmd.optBoolean("confirmOk", false)

        ensureScreenAwake()

        val fgPkg = TvAccessibilityService.lastForegroundPackage
        val onTv360 = if (fgPkg.isNotBlank()) {
            fgPkg.contains("tv360", ignoreCase = true)
        } else {
            lastAppLabel == "TV360"
        }

        if (ensureApp && !onTv360) {
            var switched = false
            val acc = TvAccessibilityService.instance
            if (acc != null) {
                for (pkg in TV360_PACKAGES) {
                    val intent = resolveLaunchIntent(pkg)
                    if (intent != null && acc.launchActivitySafely(intent)) {
                        switched = true
                        break
                    }
                }
            }
            if (!switched && remoteClient.isConnected) {
                switched = remoteClient.sendKey(KEYCODE_TV).isSuccess
            }
            if (!switched) {
                switched = launchFirstMatchingPackage(TV360_PACKAGES, "TV360")?.ok == true
            }
            if (switched) {
                lastAppLabel = "TV360"
                delay(CHANNEL_APP_SWITCH_DELAY_MS)
            }
        }

        val labelSuffix = if (name.isNotEmpty()) " ($name)" else ""

        // Tầng 1: Gửi từng phím số qua Remote v2 (cách nhau 250ms)
        if (remoteClient.isConnected) {
            var allSent = true
            for ((idx, ch) in digits.withIndex()) {
                if (idx > 0) delay(CHANNEL_DIGIT_DELAY_MS)
                val code = 7 + (ch - '0')
                if (remoteClient.sendKey(code).isFailure) {
                    allSent = false
                    break
                }
            }
            if (allSent) {
                if (confirmOk) {
                    delay(CHANNEL_DIGIT_DELAY_MS)
                    remoteClient.sendKey(KEYCODE_DPAD_CENTER)
                }
                lastAppLabel = "TV360"
                lastChannelNumber = digits
                lastChannelName = name
                return ExecResult(ok = true, detail = "Remote v2 chuyển kênh $digits$labelSuffix")
            }
        }

        // Tầng 2: Dự phòng qua ADB
        var adbOk = true
        for ((idx, ch) in digits.withIndex()) {
            if (idx > 0) delay(CHANNEL_DIGIT_DELAY_MS)
            val code = 7 + (ch - '0')
            if (adbClient.shell("input keyevent $code").isFailure) {
                adbOk = false
                break
            }
        }
        if (adbOk) {
            if (confirmOk) {
                delay(CHANNEL_DIGIT_DELAY_MS)
                adbClient.shell("input keyevent $KEYCODE_DPAD_CENTER")
            }
            lastAppLabel = "TV360"
            lastChannelNumber = digits
            lastChannelName = name
            return ExecResult(ok = true, detail = "ADB chuyển kênh $digits$labelSuffix")
        }

        return ExecResult(
            ok = false,
            error = "Chuyển kênh số cần ghép Remote v2 (6466) hoặc kết nối ADB (127.0.0.1:5555) trên Box"
        )
    }

    private fun handleApp(cmd: JSONObject): ExecResult {
        val candidates = mutableListOf<String>()
        val primary = cmd.optString("packageName", "").trim()
        if (primary.isNotEmpty()) candidates.add(primary)
        val fallbacks = cmd.optJSONArray("fallbackPackages")
        if (fallbacks != null) {
            for (i in 0 until fallbacks.length()) {
                val pkg = fallbacks.optString(i, "").trim()
                if (pkg.isNotEmpty() && pkg !in candidates) candidates.add(pkg)
            }
        }
        if (candidates.isEmpty()) {
            return ExecResult(ok = false, error = "Thiếu tên gói ứng dụng")
        }

        val displayName = cmd.optString("name", primary).ifBlank { primary }
        ensureScreenAwake()

        return launchFirstMatchingPackage(candidates, displayName)
            ?: ExecResult(ok = false, error = "Không tìm thấy ứng dụng $displayName trên Box")
    }

    private fun handleYoutube(cmd: JSONObject): ExecResult {
        val rawInput = cmd.optString("input", "")
        val mode = cmd.optString("mode", "autoplay")
        val fallbackTitle = cmd.optString("title", "")

        val resolved = youtubeResolver.resolve(rawInput, mode, fallbackTitle).getOrElse { err ->
            return ExecResult(ok = false, error = err.message ?: "Link YouTube không hợp lệ")
        }

        ensureScreenAwake()
        val launchUrl = resolved.launchUrl

        // Tầng 1: Remote v2 AppLink (mở thẳng video/kênh, vượt BAL 100%)
        if (remoteClient.isConnected && remoteClient.launchAppLink(launchUrl).isSuccess) {
            lastAppLabel = "YouTube"
            lastYouTubeTitle = resolved.title
            return ExecResult(ok = true, detail = "Remote v2 mở YouTube: ${resolved.title}")
        }

        // Tầng 2: Trợ năng vượt BAL mở ACTION_VIEW
        val acc = TvAccessibilityService.instance
        if (acc != null) {
            for (pkg in YOUTUBE_TARGET_PACKAGES) {
                val intent = buildYouTubeViewIntent(launchUrl, pkg)
                if (pkg == null && intent.resolveActivity(context.packageManager) == null) continue
                if (acc.launchActivitySafely(intent)) {
                    lastAppLabel = "YouTube"
                    lastYouTubeTitle = resolved.title
                    return ExecResult(ok = true, detail = "Trợ năng mở YouTube: ${resolved.title}")
                }
            }
        }

        val overlayGranted = isOverlayPermissionGranted()

        // Tầng 2b: Quyền Hiển thị trên ứng dụng khác (vượt BAL chính thức trên Android 10-14 khi Box ẩn Trợ năng)
        if (overlayGranted) {
            for (pkg in YOUTUBE_TARGET_PACKAGES) {
                val intent = buildYouTubeViewIntent(launchUrl, pkg)
                if (pkg == null && intent.resolveActivity(context.packageManager) == null) continue
                try {
                    context.startActivity(intent)
                    lastAppLabel = "YouTube"
                    lastYouTubeTitle = resolved.title
                    return ExecResult(
                        ok = true,
                        detail = formatIntentLaunchDetail(
                            "Mở YouTube: ${resolved.title}",
                            Build.VERSION.SDK_INT,
                            overlayGranted = true
                        )
                    )
                } catch (_: Throwable) {
                }
            }
        }

        // Tầng 3: ADB am start
        if (adbClient.ensureConnected()) {
            val safeUrl = escapeSingleQuotes(launchUrl)
            for (pkg in YOUTUBE_TARGET_PACKAGES) {
                val pkgArg = if (pkg != null) " -p $pkg" else ""
                val adbRes = adbClient.shell("am start -a android.intent.action.VIEW -d '$safeUrl'$pkgArg")
                val out = adbRes.getOrDefault("")
                if (adbRes.isSuccess &&
                    !out.contains("Error:", ignoreCase = true) &&
                    !out.contains("Exception", ignoreCase = true)
                ) {
                    lastAppLabel = "YouTube"
                    lastYouTubeTitle = resolved.title
                    return ExecResult(ok = true, detail = "ADB mở YouTube: ${resolved.title}")
                }
            }
        }

        // Tầng 4: Fallback Intent từ Service (Android 10+ có thể chặn BAL khi chạy ngầm)
        for (pkg in YOUTUBE_TARGET_PACKAGES) {
            val intent = buildYouTubeViewIntent(launchUrl, pkg)
            if (pkg == null && intent.resolveActivity(context.packageManager) == null) continue
            try {
                context.startActivity(intent)
                lastAppLabel = "YouTube"
                lastYouTubeTitle = resolved.title
                return ExecResult(
                    ok = true,
                    detail = formatIntentLaunchDetail(
                        "Intent mở YouTube: ${resolved.title}",
                        Build.VERSION.SDK_INT,
                        overlayGranted = overlayGranted
                    )
                )
            } catch (_: Throwable) {
            }
        }

        return ExecResult(
            ok = false,
            error = "Không mở được YouTube trên Box (hãy ghép Remote v2, bật Trợ năng hoặc cài YouTube)"
        )
    }

    private fun handleText(cmd: JSONObject): ExecResult {
        val raw = cmd.optString("text", "")
            .replace("\r", "")
            .replace("\n", "")
            .trim()
        if (raw.isEmpty()) return ExecResult(ok = false, error = "Nội dung trống")
        val submit = cmd.optBoolean("submit", true)

        val fullCmd = buildAdbTextCommand(raw, submit)
            ?: return ExecResult(ok = false, error = "Nội dung chỉ hỗ trợ ký tự hợp lệ khi gõ qua ADB")

        val res = adbClient.shell(fullCmd)
        return if (res.isSuccess) {
            ExecResult(ok = true, detail = "Đã gửi chữ: $raw")
        } else {
            ExecResult(ok = false, error = "Gõ chữ từ xa cần bật ADB (127.0.0.1:5555) trên Box")
        }
    }

    private fun launchFirstMatchingPackage(candidates: List<String>, displayName: String): ExecResult? {
        val acc = TvAccessibilityService.instance

        // Tầng 1: Trợ năng (vượt BAL trên Android 10–14)
        if (acc != null) {
            for (pkg in candidates) {
                val intent = resolveLaunchIntent(pkg) ?: continue
                if (acc.launchActivitySafely(intent)) {
                    lastAppLabel = displayName
                    return ExecResult(ok = true, detail = "Trợ năng mở $displayName ($pkg)")
                }
            }
        }

        val overlayGranted = isOverlayPermissionGranted()

        // Trên Android 10+ (khi chưa có quyền Hiển thị trên ứng dụng khác), thử ADB monkey trước startActivity để tránh bị BAL chặn im lặng
        if (shouldPreferAdbBeforeStartActivity(Build.VERSION.SDK_INT, overlayGranted) && adbClient.ensureConnected()) {
            for (pkg in candidates) {
                if (launchPackageViaAdb(pkg)) {
                    lastAppLabel = displayName
                    return ExecResult(ok = true, detail = "ADB mở $displayName ($pkg)")
                }
            }
        }

        // Tầng 2: Intent trực tiếp (vượt BAL 100% khi có SYSTEM_ALERT_WINDOW)
        for (pkg in candidates) {
            val intent = resolveLaunchIntent(pkg) ?: continue
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                lastAppLabel = displayName
                return ExecResult(
                    ok = true,
                    detail = formatIntentLaunchDetail("Mở $displayName ($pkg)", Build.VERSION.SDK_INT, overlayGranted)
                )
            } catch (_: Throwable) {
            }
        }

        // Tầng 3: Dự phòng ADB monkey (cho Android < 10 khi Intent thất bại)
        if (adbClient.ensureConnected()) {
            for (pkg in candidates) {
                if (launchPackageViaAdb(pkg)) {
                    lastAppLabel = displayName
                    return ExecResult(ok = true, detail = "ADB mở $displayName ($pkg)")
                }
            }
        }

        return null
    }

    private fun resolveLaunchIntent(pkg: String): Intent? {
        val pm = context.packageManager
        return pm.getLeanbackLaunchIntentForPackage(pkg)
            ?: pm.getLaunchIntentForPackage(pkg)
    }

    private fun launchPackageViaAdb(pkg: String): Boolean {
        if (!SAFE_PACKAGE_REGEX.matches(pkg)) return false
        val leanbackRes = adbClient.shell("monkey -p $pkg -c android.intent.category.LEANBACK_LAUNCHER 1")
        if (leanbackRes.isSuccess && !leanbackRes.getOrDefault("").contains("No activities found")) {
            return true
        }
        val launcherRes = adbClient.shell("monkey -p $pkg -c android.intent.category.LAUNCHER 1")
        return launcherRes.isSuccess && !launcherRes.getOrDefault("").contains("No activities found")
    }

    private fun buildYouTubeViewIntent(url: String, packageName: String?): Intent {
        return Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (packageName != null) {
                setPackage(packageName)
            }
        }
    }

    private fun updateLabelFromKey(key: String) {
        when (key) {
            "HOME" -> lastAppLabel = "Trang chủ Android TV"
            "TV" -> lastAppLabel = "TV360"
        }
    }

    private fun ensureScreenAwake() {
        if (!powerManager.isInteractive) {
            wakeScreenNative()
            if (remoteClient.isConnected) {
                remoteClient.sendKey(KEYCODE_WAKEUP)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreenNative() {
        try {
            val wl = powerManager.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "tv360bridge:wake"
            )
            wl.acquire(3000L)
        } catch (_: Throwable) {
        }
    }

    private fun resolveCurrentAppName(fgPkg: String): String {
        if (fgPkg.isBlank()) return lastAppLabel
        friendlyAppNames[fgPkg]?.let { return it }
        return try {
            val ai = context.packageManager.getApplicationInfo(fgPkg, 0)
            context.packageManager.getApplicationLabel(ai).toString().takeIf { it.isNotBlank() } ?: lastAppLabel
        } catch (_: Throwable) {
            lastAppLabel
        }
    }

    fun buildStateJson(online: Boolean = true): String {
        val remoteConnected = remoteClient.isConnected
        val (volPct, muted) = if (remoteConnected && remoteVolumeMax > 0) {
            val pct = ((remoteVolumeLevel.toFloat() / remoteVolumeMax.toFloat()) * 100f)
                .roundToInt()
                .coerceIn(0, 100)
            pct to remoteMuted
        } else {
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val pct = ((curVol.toFloat() / maxVol.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
            pct to audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
        }

        val powerOn = if (remoteConnected) {
            remotePowerState ?: powerManager.isInteractive
        } else {
            powerManager.isInteractive
        }

        val fgPkg = TvAccessibilityService.lastForegroundPackage
        val currentApp = resolveCurrentAppName(fgPkg)
        val inYouTube = fgPkg.contains("youtube", ignoreCase = true) || currentApp.equals("YouTube", ignoreCase = true)
        val rawScreenTitle = TvAccessibilityService.lastScreenTitle.trim()
        val screenTitle = if (rawScreenTitle.isNotBlank()) {
            rawScreenTitle
        } else if (inYouTube && lastYouTubeTitle.isNotBlank()) {
            lastYouTubeTitle
        } else {
            ""
        }

        val pairingLower = remoteClient.pairingState.name.lowercase(Locale.US)
        val adbOk = adbClient.isConnected
        val overlayOk = isOverlayPermissionGranted()
        val accOk = TvAccessibilityService.isEnabled()
        val batteryOk = isBatteryOptimizationIgnored()

        val engine = when {
            remoteConnected -> "atv_remote_v2"
            adbOk -> "adb"
            overlayOk -> "overlay"
            accOk -> "accessibility"
            else -> "basic"
        }

        val enginesObj = JSONObject().apply {
            put("remoteV2", if (remoteConnected) "connected" else pairingLower)
            put("adb", adbOk)
            put("overlay", overlayOk)
            put("accessibility", accOk)
            put("batteryUnrestricted", batteryOk)
        }

        return JSONObject().apply {
            put("online", online)
            put("power", powerOn)
            put("volume", volPct)
            put("muted", muted)
            put("currentApp", currentApp)
            put("currentPackage", fgPkg)
            put("screenTitle", screenTitle)
            if (lastChannelNumber.isNotEmpty()) put("channelNumber", lastChannelNumber)
            if (lastChannelName.isNotEmpty()) put("channelName", lastChannelName)
            put("engine", engine)
            put("engines", enginesObj)
            put("pairingState", pairingLower)
            put("model", Build.MODEL ?: "Android TV")
            put("appVersion", APP_VERSION)
            put("updatedAt", System.currentTimeMillis())
        }.toString()
    }

    companion object {
        const val APP_VERSION = "2.0.2"
        private const val KEYCODE_DPAD_CENTER = 23
        private const val KEYCODE_TV = 170
        private const val KEYCODE_WAKEUP = 224
        private const val CHANNEL_APP_SWITCH_DELAY_MS = 1200L
        private const val CHANNEL_DIGIT_DELAY_MS = 250L

        private val TV360_PACKAGES = listOf(
            "com.viettel.tv360.tv",
            "com.viettel.tv360",
            "vn.viettel.tv360"
        )
        private val YOUTUBE_TARGET_PACKAGES = listOf(
            "com.google.android.youtube.tv",
            "com.google.android.youtube",
            null
        )

        private val COMBINING_MARKS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")
        private val WHITESPACE_RUN_REGEX = Regex("\\s+")
        private val SAFE_PACKAGE_REGEX = Regex("^[a-zA-Z0-9._]+$")

        fun stripVietnameseDiacritics(input: String): String {
            val replaced = input.replace('Đ', 'D').replace('đ', 'd')
            val normalized = Normalizer.normalize(replaced, Normalizer.Form.NFD)
            return COMBINING_MARKS_REGEX.replace(normalized, "")
        }

        fun escapeSingleQuotes(value: String): String = value.replace("'", "'\\''")

        internal fun shouldPreferAdbBeforeStartActivity(
            sdkInt: Int,
            overlayGranted: Boolean = false
        ): Boolean = sdkInt >= Build.VERSION_CODES.Q && !overlayGranted

        internal fun formatIntentLaunchDetail(
            baseDetail: String,
            sdkInt: Int,
            overlayGranted: Boolean = false
        ): String = when {
            sdkInt >= Build.VERSION_CODES.Q && overlayGranted -> "$baseDetail (vượt chạy ngầm ✅)"
            sdkInt >= Build.VERSION_CODES.Q ->
                "$baseDetail (⚠️ Android 10+ có thể chặn mở từ nền — hãy ghép Remote v2 hoặc bật Hiển thị trên ứng dụng khác)"
            else -> baseDetail
        }

        /**
         * Chuẩn hóa văn bản tiếng Việt sang ASCII không dấu và đóng gói thành lệnh `adb shell input text`
         * an toàn (escape dấu nháy đơn, thay khoảng trắng bằng `%s`, bảo toàn `%s` nguyên bản nếu có).
         */
        fun buildAdbTextCommand(rawText: String, submit: Boolean): String? {
            val stripped = stripVietnameseDiacritics(rawText)
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace('\t', ' ')
                .trim()
            val asciiOnly = buildString(stripped.length) {
                for (ch in stripped) {
                    if (ch.code in 0x20..0x7E) append(ch)
                }
            }.trim()
            if (asciiOnly.isEmpty()) return null

            val chunks = ArrayList<String>(2)
            var start = 0
            var idx = asciiOnly.indexOf("%s")
            while (idx >= 0) {
                chunks += asciiOnly.substring(start, idx + 1)
                start = idx + 1
                idx = asciiOnly.indexOf("%s", start)
            }
            if (start < asciiOnly.length) {
                chunks += asciiOnly.substring(start)
            }

            val textCommands = chunks.joinToString(" && ") { chunk ->
                val encodedSpaces = WHITESPACE_RUN_REGEX.replace(chunk, "%s")
                "input text '${escapeSingleQuotes(encodedSpaces)}'"
            }
            return if (submit) "$textCommands && input keyevent 66" else textCommands
        }
    }
}
