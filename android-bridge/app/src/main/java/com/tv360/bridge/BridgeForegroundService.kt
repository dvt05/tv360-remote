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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

class BridgeForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.tv360.bridge.ACTION_START"
        const val ACTION_STOP = "com.tv360.bridge.ACTION_STOP"
        const val ACTION_TEST_ADB = "com.tv360.bridge.ACTION_TEST_ADB"

        private const val CHANNEL_ID = "tv360_bridge_service"
        private const val NOTIF_ID = 3601

        fun start(context: Context) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun testAdb(context: Context) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_TEST_ADB
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var adbClient: LocalAdbClient
    private lateinit var executor: CommandExecutor
    private var mqttClient: MqttWsClient? = null
    private var currentConfig: BridgeConfig? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        adbClient = LocalAdbClient(applicationContext)
        executor = CommandExecutor(applicationContext, adbClient)
        acquireLocks()
        registerNetworkWatch()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBridgeAndSelf()
                return START_NOT_STICKY
            }
            ACTION_TEST_ADB -> {
                promoteToForeground("Đang thử kết nối ADB nội bộ...")
                scope.launch { runAdbProbe() }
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

    private fun startMqttBridge(cfg: BridgeConfig) {
        currentConfig = cfg
        mqttClient?.shutdown()

        BridgeStateStore.update {
            it.copy(
                running = true,
                mqttStatus = "Đang kết nối MQTT Cloud...",
                mqttConnected = false,
                accessibilityReady = TvAccessibilityService.isEnabled()
            )
        }
        BridgeStateStore.log("Khởi động Bridge → phòng ${cfg.roomId}")

        // Kiểm tra ADB sẵn trên luồng nền
        scope.launch {
            adbClient.ensureConnected()
            updateEngineStatusUi()
        }

        val lwtPayload = JSONObject().apply {
            put("online", false)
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
                publishStateNow()
            },
            onMessage = { topic, payload ->
                if (topic == cfg.cmdTopic) {
                    scope.launch { handleIncomingCommand(cfg, payload) }
                }
            }
        )

        mqttClient = client
        client.subscribe(cfg.cmdTopic, 0)
        client.connect()
    }

    private fun handleIncomingCommand(cfg: BridgeConfig, payload: String) {
        val cmd = try {
            JSONObject(payload)
        } catch (_: Throwable) {
            return
        }
        val cmdId = cmd.optString("id", "")
        val type = cmd.optString("type", "?")

        if (!Protocol.verifyCommandSignature(cmd, cfg.pin)) {
            BridgeStateStore.log("✗ Từ chối lệnh sai Mã PIN ($type)")
            val rejectAck = JSONObject().apply {
                put("id", cmdId)
                put("ok", false)
                put("error", "Sai mã PIN xác thực!")
                put("ts", System.currentTimeMillis())
            }.toString()
            mqttClient?.publish(cfg.ackTopic, rejectAck, qos = 0, retain = false)
            return
        }

        val result = executor.execute(cmd)
        updateEngineStatusUi()

        if (result.ok) {
            BridgeStateStore.log("✓ [$type] ${result.detail}")
        } else {
            BridgeStateStore.log("✗ [$type] ${result.error}")
        }

        val ack = JSONObject().apply {
            put("id", cmdId)
            put("ok", result.ok)
            if (result.detail.isNotEmpty()) put("detail", result.detail)
            if (result.error.isNotEmpty()) put("error", result.error)
            put("ts", System.currentTimeMillis())
        }.toString()

        mqttClient?.publish(cfg.ackTopic, ack, qos = 0, retain = false)
        publishStateNow()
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
        val adbOk = adbClient.isConnected
        val accOk = TvAccessibilityService.isEnabled()
        val summary = when {
            adbOk -> "ADB Nội bộ (127.0.0.1:5555) ✅ — Đầy đủ 100% phím"
            accOk -> "Chế độ Dự phòng (Trợ năng + Hệ thống) ⚠️ — Bật ADB để bấm D-Pad/Số"
            else -> "Chế độ Cơ bản (Âm lượng + Mở App) ⚠️ — Hãy bấm Kết nối ADB bên dưới"
        }
        BridgeStateStore.update {
            it.copy(
                adbReady = adbOk,
                accessibilityReady = accOk,
                engineSummary = summary
            )
        }
    }

    private fun publishStateNow() {
        val cfg = currentConfig ?: return
        val stateJson = executor.buildStateJson(online = true)
        mqttClient?.publish(cfg.stateTopic, stateJson, qos = 0, retain = true)
    }

    private fun stopBridgeAndSelf() {
        val cfg = currentConfig
        if (cfg != null) {
            val offlineJson = JSONObject().apply {
                put("online", false)
                put("updatedAt", System.currentTimeMillis())
            }.toString()
            mqttClient?.publish(cfg.stateTopic, offlineJson, qos = 0, retain = true)
        }
        mqttClient?.shutdown()
        mqttClient = null
        BridgeStateStore.update {
            it.copy(running = false, mqttConnected = false, mqttStatus = "Đã tạm dừng")
        }
        BridgeStateStore.log("Đã dừng dịch vụ chạy ngầm")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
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
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            networkCallback?.let {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(it)
            }
        } catch (_: Throwable) {
        }
        releaseLocks()
        mqttClient?.shutdown()
        adbClient.close()
        scope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
