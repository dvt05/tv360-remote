package com.tv360.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.tv360.bridge.atvremote.AndroidTvRemoteClient
import com.tv360.bridge.atvremote.PairingState
import com.tv360.bridge.atvremote.TvCertStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

class BridgeForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.tv360.bridge.ACTION_START"
        const val ACTION_STOP = "com.tv360.bridge.ACTION_STOP"
        const val ACTION_TEST_ADB = "com.tv360.bridge.ACTION_TEST_ADB"
        const val ACTION_PAIR_START = "com.tv360.bridge.ACTION_PAIR_START"
        const val ACTION_PAIR_FINISH = "com.tv360.bridge.ACTION_PAIR_FINISH"
        const val ACTION_PAIR_CANCEL = "com.tv360.bridge.ACTION_PAIR_CANCEL"
        const val EXTRA_PAIR_CODE = "code"

        private const val CHANNEL_ID = "tv360_bridge_service"
        private const val NOTIF_ID = 3601
        private const val COMMAND_QUEUE_CAPACITY = 32
        private const val CONTEXT_PUBLISH_INTERVAL_MS = 1500L
        private val PAIR_COMMAND_TYPES = setOf("PAIR_TV_START", "PAIR_TV_FINISH", "PAIR_TV_CANCEL")

        fun start(context: Context) {
            startAction(context, ACTION_START)
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, BridgeForegroundService::class.java))
            } catch (_: Throwable) {
            }
        }

        fun testAdb(context: Context) {
            startAction(context, ACTION_TEST_ADB)
        }

        fun startPairing(context: Context) {
            startAction(context, ACTION_PAIR_START)
        }

        fun finishPairing(context: Context, code: String) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_PAIR_FINISH
                putExtra(EXTRA_PAIR_CODE, code)
            }
            startForegroundCompat(context, intent)
        }

        fun cancelPairing(context: Context) {
            startAction(context, ACTION_PAIR_CANCEL)
        }

        private fun startAction(context: Context, actionName: String) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = actionName
            }
            startForegroundCompat(context, intent)
        }

        private fun startForegroundCompat(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commandChannel = Channel<Pair<BridgeConfig, JSONObject>>(capacity = COMMAND_QUEUE_CAPACITY)
    private val replayCache = ReplayCache(maxSize = 200, ttlMs = 180_000L)
    private val contextPublishLock = Any()

    private lateinit var certStore: TvCertStore
    private lateinit var remoteClient: AndroidTvRemoteClient
    private lateinit var adbClient: LocalAdbClient
    private lateinit var executor: CommandExecutor

    @Volatile
    private var mqttClient: MqttWsClient? = null

    @Volatile
    private var currentConfig: BridgeConfig? = null

    @Volatile
    private var lastLoggedRemoteKey: String = ""

    @Volatile
    private var serviceDestroyed: Boolean = false

    private var lastContextPublishUptimeMs: Long = 0L
    private var trailingContextPublishJob: Job? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val storageCtx = BridgeConfig.storageContext(applicationContext)
        certStore = TvCertStore(storageCtx.filesDir)
        adbClient = LocalAdbClient(storageCtx)
        remoteClient = AndroidTvRemoteClient(
            certStore = certStore,
            onStateChanged = { connected, pairingState, detail ->
                if (!connected && ::executor.isInitialized) {
                    executor.clearRemoteTelemetry()
                }
                val logKey = "$connected:${pairingState.name}:$detail"
                if (logKey != lastLoggedRemoteKey) {
                    lastLoggedRemoteKey = logKey
                    BridgeStateStore.log("Remote v2: $detail")
                }
                if (::executor.isInitialized) {
                    updateEngineStatusUi()
                    publishStateNow()
                }
            },
            onTvPowerChanged = { started ->
                if (::executor.isInitialized) {
                    executor.updateRemotePower(started)
                    publishStateNow()
                }
            },
            onVolumeChanged = { level, max, muted ->
                if (::executor.isInitialized) {
                    executor.updateRemoteVolume(level, max, muted)
                    publishStateNow()
                }
            }
        )
        executor = CommandExecutor(applicationContext, remoteClient, adbClient, YouTubeResolver())

        TvAccessibilityService.onContextChanged = { _, title ->
            BridgeStateStore.update { it.copy(screenTitle = title) }
            scheduleRateLimitedContextPublish()
        }
        TvAccessibilityService.onServiceStatusChanged = { _ ->
            updateEngineStatusUi()
            publishStateNow()
        }

        startCommandWorker()
        acquireLocks()
        registerNetworkWatch()
        updateEngineStatusUi()
        remoteClient.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TEST_ADB -> {
                promoteToForeground("Đang thử kết nối ADB nội bộ...")
                ensureMqttRunningIfConfigured()
                scope.launch {
                    runAdbProbe()
                    restoreNotificationOrStopIfIdle(startId)
                }
                return START_STICKY
            }
            ACTION_PAIR_START -> {
                promoteToForeground("Đang yêu cầu TV hiện mã Remote v2...")
                ensureMqttRunningIfConfigured()
                scope.launch {
                    BridgeStateStore.log("Đang mở phiên ghép Remote v2 (cổng 6467)...")
                    val res = remoteClient.startPairing()
                    if (res.isSuccess) {
                        BridgeStateStore.log("✓ ${res.getOrDefault("TV đang hiện mã 6 ký tự")}")
                    } else {
                        BridgeStateStore.log("✗ Lỗi khởi tạo Remote v2: ${res.exceptionOrNull()?.message}")
                    }
                    updateEngineStatusUi()
                    publishStateNow()
                    restoreNotificationOrStopIfIdle(startId)
                }
                return START_STICKY
            }
            ACTION_PAIR_FINISH -> {
                val code = intent.getStringExtra(EXTRA_PAIR_CODE).orEmpty().trim()
                promoteToForeground("Đang xác nhận mã Remote v2...")
                ensureMqttRunningIfConfigured()
                scope.launch {
                    val res = remoteClient.finishPairing(code)
                    if (res.isSuccess) {
                        BridgeStateStore.log("✓ ${res.getOrDefault("Đã ghép Remote v2")}")
                    } else {
                        BridgeStateStore.log("✗ Ghép Remote v2 thất bại: ${res.exceptionOrNull()?.message}")
                    }
                    updateEngineStatusUi()
                    publishStateNow()
                    restoreNotificationOrStopIfIdle(startId)
                }
                return START_STICKY
            }
            ACTION_PAIR_CANCEL -> {
                promoteToForeground("Đang hủy phiên ghép Remote v2...")
                ensureMqttRunningIfConfigured()
                scope.launch {
                    remoteClient.cancelPairing()
                    BridgeStateStore.log("Đã hủy phiên ghép Remote v2")
                    updateEngineStatusUi()
                    publishStateNow()
                    restoreNotificationOrStopIfIdle(startId)
                }
                return START_STICKY
            }
            else -> {
                val cfg = BridgeConfig.load(applicationContext)
                promoteToForeground("Đang kết nối phòng ${cfg.roomId}...")
                startMqttBridge(cfg)
                return START_STICKY
            }
        }
    }

    private fun ensureMqttRunningIfConfigured() {
        if (mqttClient != null) return
        val cfg = BridgeConfig.load(applicationContext)
        if (cfg.autoStart) {
            startMqttBridge(cfg)
        }
    }

    private fun restoreNotificationOrStopIfIdle(startId: Int) {
        if (serviceDestroyed) return
        if (mqttClient != null) {
            val cfg = currentConfig
            val st = BridgeStateStore.state.value
            val text = if (st.mqttConnected && cfg != null) {
                "Online · Phòng ${cfg.roomId}"
            } else {
                st.mqttStatus
            }
            updateNotification(text)
            return
        }
        if (remoteClient.pairingState == PairingState.AWAITING_CODE) {
            updateNotification("TV đang hiện mã Remote v2 — nhập 6 ký tự trên TV")
            return
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun startCommandWorker() {
        scope.launch {
            for ((cfg, cmd) in commandChannel) {
                val cmdId = cmd.optString("id", "")
                val type = cmd.optString("type", "?")
                val result = try {
                    executor.execute(cmd)
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    ExecResult(ok = false, error = e.message ?: "Lỗi thực thi lệnh")
                }
                logAndAckCommandResult(cfg, cmdId, type, result)
            }
        }
    }

    private fun startMqttBridge(cfg: BridgeConfig) {
        val prevCfg = currentConfig
        if (prevCfg != null && prevCfg.stateTopic != cfg.stateTopic) {
            val offlineJson = executor.buildStateJson(online = false)
            mqttClient?.publish(prevCfg.stateTopic, offlineJson, qos = 0, retain = true)
        }
        currentConfig = cfg
        mqttClient?.shutdown()

        BridgeStateStore.update {
            it.copy(
                running = true,
                mqttStatus = "Đang kết nối MQTT Cloud...",
                mqttConnected = false,
                overlayReady = executor.isOverlayPermissionGranted(),
                accessibilityReady = TvAccessibilityService.isEnabled(),
                batteryUnrestricted = executor.isBatteryOptimizationIgnored()
            )
        }
        BridgeStateStore.log("Khởi động Bridge → phòng ${cfg.roomId}")

        scope.launch {
            adbClient.ensureConnected()
            updateEngineStatusUi()
            publishStateNow()
        }

        val lwtPayload = JSONObject().apply {
            put("online", false)
            put("appVersion", CommandExecutor.APP_VERSION)
            put("updatedAt", System.currentTimeMillis())
        }.toString()

        val clientId = "box_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val client = MqttWsClient(
            url = cfg.brokerUrl,
            clientId = clientId,
            username = cfg.username,
            password = cfg.password,
            keepAliveSec = 25,
            willTopic = cfg.stateTopic,
            willPayload = lwtPayload,
            willRetain = true,
            onStatusChange = { connected, statusText ->
                BridgeStateStore.update {
                    it.copy(mqttConnected = connected, mqttStatus = statusText)
                }
                updateNotification(if (connected) "Online · Phòng ${cfg.roomId}" else statusText)
            },
            onConnected = {
                BridgeStateStore.log("MQTT đã kết nối (${cfg.brokerUrl})")
                updateEngineStatusUi()
                publishStateNow()
            },
            onMessage = { topic, payload ->
                if (topic == cfg.cmdTopic) {
                    handleIncomingMqttMessage(cfg, payload)
                }
            }
        )

        mqttClient = client
        client.subscribe(cfg.cmdTopic, 0)
        client.connect()
    }

    private fun handleIncomingMqttMessage(cfg: BridgeConfig, payload: String) {
        val cmd = try {
            JSONObject(payload)
        } catch (_: Throwable) {
            return
        }
        val cmdId = cmd.optString("id", "")
        val type = cmd.optString("type", "?")

        val verify = Protocol.verifyCommand(cmd, cfg.roomId, cfg.pin, replayCache)
        if (!verify.ok) {
            BridgeStateStore.log("✗ Từ chối [$type]: ${verify.error}")
            sendAck(cfg, cmdId, ExecResult(ok = false, error = verify.error))
            return
        }

        if (type in PAIR_COMMAND_TYPES) {
            scope.launch { handlePairingCommand(cfg, cmd) }
            return
        }

        if (!commandChannel.trySend(cfg to cmd).isSuccess) {
            val err = "Hàng đợi lệnh đang đầy (32), vui lòng thử lại"
            BridgeStateStore.log("✗ [$type] $err")
            sendAck(cfg, cmdId, ExecResult(ok = false, error = err))
        }
    }

    private fun handlePairingCommand(cfg: BridgeConfig, cmd: JSONObject) {
        val cmdId = cmd.optString("id", "")
        val type = cmd.optString("type", "")
        val result = when (type) {
            "PAIR_TV_START" -> {
                val res = remoteClient.startPairing()
                if (res.isSuccess) {
                    ExecResult(ok = true, detail = res.getOrDefault("TV đang hiện mã 6 ký tự"))
                } else {
                    ExecResult(ok = false, error = res.exceptionOrNull()?.message ?: "Không khởi tạo được ghép Remote v2")
                }
            }
            "PAIR_TV_FINISH" -> {
                val code = cmd.optString("code", "").trim()
                val res = remoteClient.finishPairing(code)
                if (res.isSuccess) {
                    ExecResult(ok = true, detail = res.getOrDefault("Đã ghép Remote v2 thành công"))
                } else {
                    ExecResult(ok = false, error = res.exceptionOrNull()?.message ?: "Mã ghép Remote v2 không hợp lệ")
                }
            }
            "PAIR_TV_CANCEL" -> {
                remoteClient.cancelPairing()
                ExecResult(ok = true, detail = "Đã hủy phiên ghép Remote v2")
            }
            else -> ExecResult(ok = false, error = "Lệnh ghép không hỗ trợ: $type")
        }
        logAndAckCommandResult(cfg, cmdId, type, result)
    }

    private fun logAndAckCommandResult(cfg: BridgeConfig, cmdId: String, type: String, result: ExecResult) {
        updateEngineStatusUi()
        if (result.ok) {
            BridgeStateStore.log("✓ [$type] ${result.detail}")
        } else {
            BridgeStateStore.log("✗ [$type] ${result.error}")
        }
        sendAck(cfg, cmdId, result)
        publishStateNow()
    }

    private fun sendAck(cfg: BridgeConfig, cmdId: String, result: ExecResult) {
        val ack = JSONObject().apply {
            put("id", cmdId)
            put("ok", result.ok)
            if (result.detail.isNotEmpty()) put("detail", result.detail)
            if (result.error.isNotEmpty()) put("error", result.error)
            put("ts", System.currentTimeMillis())
        }.toString()
        mqttClient?.publish(cfg.ackTopic, ack, qos = 0, retain = false)
    }

    private fun runAdbProbe() {
        BridgeStateStore.log("Đang gửi yêu cầu kết nối ADB 127.0.0.1:5555...")
        val res = adbClient.testConnection()
        if (res.isSuccess) {
            BridgeStateStore.log("✓ ADB 127.0.0.1:5555 đã sẵn sàng (100% phím bấm)!")
        } else {
            val msg = res.exceptionOrNull()?.message ?: "Không kết nối được"
            BridgeStateStore.log("✗ Chưa vào được ADB: $msg (Hãy bật Gỡ lỗi USB/Mạng trên Box)")
        }
        updateEngineStatusUi()
        publishStateNow()
    }

    private fun updateEngineStatusUi() {
        val remoteOk = remoteClient.isConnected
        val pairState = remoteClient.pairingState
        val pairLower = pairState.name.lowercase(Locale.US)
        val adbOk = adbClient.isConnected
        val overlayOk = executor.isOverlayPermissionGranted()
        val accOk = TvAccessibilityService.isEnabled()
        val batteryOk = executor.isBatteryOptimizationIgnored()

        val summary = when {
            remoteOk -> if (adbOk) {
                "Remote v2 (6466) + ADB ✅ — Đầy đủ 100%, bất tử sau mất điện"
            } else {
                "Remote v2 (6466) ✅ — Bất tử sau mất điện"
            }
            adbOk -> "ADB Nội bộ (127.0.0.1:5555) ✅ — Đầy đủ 100% phím"
            overlayOk -> "Hiển thị trên app khác ✅ — Mở YouTube & TV360 từ nền 100%"
            accOk -> "Trợ năng dự phòng ⚠️ — Hãy ghép Remote v2 để bấm D-Pad/Số"
            else -> "Chế độ Cơ bản ⚠️ — Hãy ghép Remote v2 hoặc bật Mở YouTube từ nền"
        }

        BridgeStateStore.update {
            it.copy(
                remoteV2Ready = remoteOk,
                pairingState = pairLower,
                adbReady = adbOk,
                overlayReady = overlayOk,
                accessibilityReady = accOk,
                batteryUnrestricted = batteryOk,
                screenTitle = TvAccessibilityService.lastScreenTitle,
                engineSummary = summary
            )
        }
    }

    private fun scheduleRateLimitedContextPublish() {
        val nowMs = SystemClock.uptimeMillis()
        synchronized(contextPublishLock) {
            val elapsed = nowMs - lastContextPublishUptimeMs
            if (elapsed >= CONTEXT_PUBLISH_INTERVAL_MS) {
                trailingContextPublishJob?.cancel()
                trailingContextPublishJob = null
                lastContextPublishUptimeMs = nowMs
                publishStateNow()
                return
            }
            val remainingMs = CONTEXT_PUBLISH_INTERVAL_MS - elapsed
            if (trailingContextPublishJob?.isActive == true) return
            trailingContextPublishJob = scope.launch {
                delay(remainingMs)
                synchronized(contextPublishLock) {
                    lastContextPublishUptimeMs = SystemClock.uptimeMillis()
                    trailingContextPublishJob = null
                }
                publishStateNow()
            }
        }
    }

    private fun publishStateNow() {
        val cfg = currentConfig ?: return
        val stateJson = executor.buildStateJson(online = true)
        mqttClient?.publish(cfg.stateTopic, stateJson, qos = 0, retain = true)
    }

    private fun promoteToForeground(text: String) {
        val notif = buildNotification(text)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
    }

    private fun updateNotification(text: String) {
        if (serviceDestroyed) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TV360 Bridge đang chạy ngầm")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "TV360 Bridge Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Giữ kết nối điều khiển từ xa qua 4G/MQTT cho Box Viettel"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tv360bridge:mqtt")
                .apply { acquire() }

            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "tv360bridge:wifi").apply { acquire() }
        } catch (_: Throwable) {
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Throwable) {
        }
    }

    private fun registerNetworkWatch() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    mqttClient?.triggerReconnectNow()
                    remoteClient.triggerReconnectNow()
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        serviceDestroyed = true
        super.onDestroy()
        TvAccessibilityService.onContextChanged = null
        TvAccessibilityService.onServiceStatusChanged = null
        try {
            networkCallback?.let {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(it)
            }
        } catch (_: Throwable) {
        }
        val cfg = currentConfig
        if (cfg != null) {
            val offlineJson = executor.buildStateJson(online = false)
            mqttClient?.publish(cfg.stateTopic, offlineJson, qos = 0, retain = true)
        }
        mqttClient?.shutdown()
        mqttClient = null
        remoteClient.shutdown()
        adbClient.close()
        releaseLocks()
        BridgeStateStore.update {
            it.copy(
                running = false,
                mqttConnected = false,
                mqttStatus = "Đã tạm dừng",
                remoteV2Ready = false,
                adbReady = false
            )
        }
        BridgeStateStore.log("Đã dừng dịch vụ chạy ngầm")
        commandChannel.close()
        scope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
