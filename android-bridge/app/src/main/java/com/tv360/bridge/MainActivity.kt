package com.tv360.bridge

import android.Manifest
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var txtMqttStatus: TextView
    private lateinit var txtRemoteV2Status: TextView
    private lateinit var txtOverlayStatus: TextView
    private lateinit var txtBatteryStatus: TextView
    private lateinit var txtEngineStatus: TextView
    private lateinit var txtPairingBig: TextView
    private lateinit var imgQrCode: ImageView
    private lateinit var txtLogs: TextView

    private lateinit var edtRoomId: EditText
    private lateinit var edtPin: EditText
    private lateinit var edtBrokerUrl: EditText
    private lateinit var edtUsername: EditText
    private lateinit var edtPassword: EditText

    private var qrRenderJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        txtMqttStatus = findViewById(R.id.txtMqttStatus)
        txtRemoteV2Status = findViewById(R.id.txtRemoteV2Status)
        txtOverlayStatus = findViewById(R.id.txtOverlayStatus)
        txtBatteryStatus = findViewById(R.id.txtBatteryStatus)
        txtEngineStatus = findViewById(R.id.txtEngineStatus)
        txtPairingBig = findViewById(R.id.txtPairingBig)
        imgQrCode = findViewById(R.id.imgQrCode)
        txtLogs = findViewById(R.id.txtLogs)

        edtRoomId = findViewById(R.id.edtRoomId)
        edtPin = findViewById(R.id.edtPin)
        edtBrokerUrl = findViewById(R.id.edtBrokerUrl)
        edtUsername = findViewById(R.id.edtUsername)
        edtPassword = findViewById(R.id.edtPassword)

        requestNotificationPermissionIfNeeded()

        val cfg = BridgeConfig.load(this)
        populateForm(cfg)

        val btnStart = findViewById<Button>(R.id.btnStartService)
        val btnShortCode = findViewById<Button>(R.id.btnShortCode)
        val btnStop = findViewById<Button>(R.id.btnStopService)
        val btnPairRemoteV2 = findViewById<Button>(R.id.btnPairRemoteV2)
        val btnBatteryOptimization = findViewById<Button>(R.id.btnBatteryOptimization)
        val btnOverlayPermission = findViewById<Button>(R.id.btnOverlayPermission)
        val btnTestAdb = findViewById<Button>(R.id.btnTestAdb)

        btnStart.setOnClickListener {
            val rawPin = edtPin.text.toString().trim()
            if (rawPin.length < MIN_PIN_LENGTH) {
                Toast.makeText(
                    this,
                    "Mã PIN bảo mật phải có ít nhất $MIN_PIN_LENGTH ký tự!",
                    Toast.LENGTH_LONG
                ).show()
                edtPin.requestFocus()
                return@setOnClickListener
            }
            val newCfg = readFormConfig(autoStart = true)
            BridgeConfig.save(this, newCfg)
            populateForm(newCfg)
            BridgeForegroundService.start(this)
            Toast.makeText(this, "Đã lưu và bật cầu nối phòng ${newCfg.roomId}", Toast.LENGTH_SHORT).show()
        }

        btnShortCode.setOnClickListener {
            val shortRoom = BridgeConfig.generateShortRoomId()
            val newPin = BridgeConfig.generatePin()
            edtRoomId.setText(shortRoom)
            edtPin.setText(newPin)
            val newCfg = readFormConfig(autoStart = true)
            BridgeConfig.save(this, newCfg)
            populateForm(newCfg)
            BridgeForegroundService.start(this)
            Toast.makeText(this, "Đã tạo mã ngắn: $shortRoom / PIN: $newPin", Toast.LENGTH_LONG).show()
        }

        btnStop.setOnClickListener {
            val existing = BridgeConfig.load(this)
            val rawPin = edtPin.text.toString().trim()
            val newCfg = if (rawPin.length >= MIN_PIN_LENGTH) {
                readFormConfig(autoStart = false)
            } else {
                existing.copy(autoStart = false)
            }
            BridgeConfig.save(this, newCfg)
            BridgeForegroundService.stop(this)
            Toast.makeText(this, "Đã tạm dừng dịch vụ cầu nối", Toast.LENGTH_SHORT).show()
        }

        btnPairRemoteV2.setOnClickListener {
            showPairRemoteV2Dialog()
        }

        btnBatteryOptimization.setOnClickListener {
            openBatteryOptimizationSettings()
        }

        btnOverlayPermission.setOnClickListener {
            openOverlayPermissionSettings()
        }

        btnTestAdb.setOnClickListener {
            Toast.makeText(
                this,
                "Đang kết nối ADB 127.0.0.1:5555... Nếu hiện hộp thoại trên TV hãy bấm Luôn cho phép → OK",
                Toast.LENGTH_LONG
            ).show()
            BridgeForegroundService.testAdb(this)
        }

        // Đặt focus mặc định vào nút chính để người dùng Box TV bấm OK là chạy ngay
        btnStart.requestFocus()

        lifecycleScope.launch {
            BridgeStateStore.state.collectLatest { st ->
                renderBridgeState(st)
            }
        }

        // Tự khởi động luôn dịch vụ nền khi vừa mở app lần đầu
        if (!BridgeStateStore.state.value.running && cfg.autoStart) {
            BridgeForegroundService.start(this)
        }
    }

    override fun onResume() {
        super.onResume()
        val overlayOk = isOverlayPermissionGrantedNow()
        val accReady = TvAccessibilityService.isEnabled()
        val batteryOk = isBatteryUnrestrictedNow()
        BridgeStateStore.update {
            it.copy(
                overlayReady = overlayOk,
                accessibilityReady = accReady,
                batteryUnrestricted = batteryOk
            )
        }
    }

    private fun renderBridgeState(st: BridgeUiState) {
        txtMqttStatus.text = "MQTT Cloud: ${st.mqttStatus}"
        txtMqttStatus.setTextColor(
            when {
                st.mqttConnected -> Color.parseColor("#34D399")
                st.running -> Color.parseColor("#FBBF24")
                else -> Color.parseColor("#F87171")
            }
        )

        val (remoteLabel, remoteColor) = when {
            st.remoteV2Ready -> "Remote v2 (6466): Đã kết nối ✅" to "#34D399"
            st.pairingState == "awaiting_code" -> "Remote v2 (6466): Đang hiện mã 6 ký tự trên TV..." to "#FBBF24"
            st.pairingState == "paired" -> "Remote v2 (6466): Đã ghép — đang kết nối..." to "#FBBF24"
            st.pairingState == "unavailable" -> "Remote v2 (6466): Chưa sẵn sàng (dùng Trợ năng/ADB)" to "#94A3B8"
            else -> "Remote v2 (6466): Chưa ghép (Bấm Ghép Remote v2)" to "#FBBF24"
        }
        txtRemoteV2Status.text = remoteLabel
        txtRemoteV2Status.setTextColor(Color.parseColor(remoteColor))

        if (st.overlayReady) {
            txtOverlayStatus.text = "Mở YouTube từ nền (Hiển thị trên app khác): Đã bật ✅"
            txtOverlayStatus.setTextColor(Color.parseColor("#34D399"))
        } else if (st.accessibilityReady) {
            txtOverlayStatus.text = "Mở YouTube từ nền (Trợ năng): Đã bật ✅"
            txtOverlayStatus.setTextColor(Color.parseColor("#34D399"))
        } else {
            txtOverlayStatus.text = "Mở YouTube từ nền (Hiển thị trên app khác): Chưa bật"
            txtOverlayStatus.setTextColor(Color.parseColor("#FBBF24"))
        }

        if (st.batteryUnrestricted) {
            txtBatteryStatus.text = "Tối ưu pin: Đã tắt (Chạy bền 24/7) ✅"
            txtBatteryStatus.setTextColor(Color.parseColor("#34D399"))
        } else {
            txtBatteryStatus.text = "Tối ưu pin: Chưa tắt (Có thể bị hệ thống ngủ)"
            txtBatteryStatus.setTextColor(Color.parseColor("#FBBF24"))
        }

        txtEngineStatus.text = "Động cơ: ${st.engineSummary}"
        txtLogs.text = if (st.logs.isEmpty()) {
            "Chưa có lệnh nào. Mở ${QrCodeGenerator.WEB_REMOTE_BASE_URL} hoặc quét mã QR bên trên bằng điện thoại để điều khiển ngay."
        } else {
            st.logs.joinToString("\n")
        }
    }

    private fun showPairRemoteV2Dialog() {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val gap = (10 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }

        val txtGuide = TextView(this).apply {
            text = "1. Bấm 'Hiện mã trên TV' để Box hiển thị mã 6 ký tự.\n2. Nhập mã (0-9, A-F) bên dưới rồi bấm Xác nhận."
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 14f
        }
        container.addView(txtGuide)

        val btnShowCode = Button(this).apply {
            text = "Hiện mã trên TV"
            isAllCaps = false
            isFocusable = true
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.bg_button_tv)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (46 * density).toInt()
            ).apply {
                topMargin = gap
            }
        }
        container.addView(btnShowCode)

        val edtCode = EditText(this).apply {
            hint = "Nhập mã 6 ký tự (VD: A1B2C3)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            filters = arrayOf(InputFilter.LengthFilter(6))
            isSingleLine = true
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setBackgroundResource(R.drawable.bg_input_tv)
            setPadding(pad, gap, pad, gap)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (46 * density).toInt()
            ).apply {
                topMargin = gap
            }
        }
        container.addView(edtCode)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Ghép Remote v2 (Cổng 6466)")
            .setView(container)
            .setPositiveButton("Xác nhận", null)
            .setNegativeButton("Hủy") { d, _ ->
                BridgeForegroundService.cancelPairing(this)
                d.dismiss()
            }
            .create()

        var statusWatchJob: Job? = null
        dialog.setOnShowListener {
            btnShowCode.requestFocus()
            btnShowCode.setOnClickListener {
                BridgeForegroundService.startPairing(this)
                txtGuide.text = "Đang yêu cầu TV hiện mã ghép 6 ký tự..."
                edtCode.requestFocus()
            }
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val code = edtCode.text.toString().trim().uppercase(Locale.US)
                if (!PAIR_HEX_REGEX.matches(code)) {
                    Toast.makeText(
                        this,
                        "Mã ghép đôi phải gồm đúng 6 ký tự hex (0-9, A-F)",
                        Toast.LENGTH_SHORT
                    ).show()
                    edtCode.requestFocus()
                    return@setOnClickListener
                }
                BridgeForegroundService.finishPairing(this, code)
                Toast.makeText(this, "Đang xác nhận mã ghép $code...", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            statusWatchJob = lifecycleScope.launch {
                BridgeStateStore.state.collectLatest { st ->
                    when {
                        st.remoteV2Ready -> txtGuide.text = "Remote v2 đã kết nối thành công ✅"
                        st.pairingState == "awaiting_code" ->
                            txtGuide.text = "TV đang hiện mã 6 ký tự — hãy nhập vào ô dưới rồi bấm Xác nhận."
                    }
                }
            }
        }
        dialog.setOnCancelListener {
            BridgeForegroundService.cancelPairing(this)
        }
        dialog.setOnDismissListener {
            statusWatchJob?.cancel()
        }
        dialog.show()
    }

    private fun openBatteryOptimizationSettings() {
        if (isBatteryUnrestrictedNow()) {
            Toast.makeText(
                this,
                "Đã tắt tiết kiệm pin — TV360 Bridge đang chạy bền 24/7 ✅",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        try {
            val reqIntent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(reqIntent)
            return
        } catch (_: Throwable) {
        }
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Throwable) {
            Toast.makeText(
                this,
                "Vào Cài đặt → Ứng dụng → TV360 Bridge → Pin → Không tối ưu hóa",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openOverlayPermissionSettings() {
        if (isOverlayPermissionGrantedNow()) {
            Toast.makeText(
                this,
                "Đã bật Hiển thị trên ứng dụng khác — mở YouTube từ nền 100% ✅",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val candidates = listOf(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                return
            } catch (_: Throwable) {
            }
        }
        Toast.makeText(
            this,
            "Vào Cài đặt → Ứng dụng → Quyền truy cập ứng dụng đặc biệt → Hiển thị trên các ứng dụng khác → bật TV360 Bridge",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun isOverlayPermissionGrantedNow(): Boolean {
        return try {
            Settings.canDrawOverlays(this)
        } catch (_: Throwable) {
            false
        }
    }

    private fun isBatteryUnrestrictedNow(): Boolean {
        return try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Throwable) {
            false
        }
    }

    private fun populateForm(cfg: BridgeConfig) {
        edtRoomId.setText(cfg.roomId)
        edtPin.setText(cfg.pin)
        edtBrokerUrl.setText(cfg.brokerUrl)
        edtUsername.setText(cfg.username)
        edtPassword.setText(cfg.password)
        txtPairingBig.text = "Mã phòng: ${cfg.roomId}   |   PIN: ${cfg.pin.ifBlank { "(Trống)" }}"
        refreshQrCode(cfg)
    }

    private fun refreshQrCode(cfg: BridgeConfig) {
        qrRenderJob?.cancel()
        val sizePx = (180 * resources.displayMetrics.density).toInt().coerceIn(240, 512)
        qrRenderJob = lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.Default) {
                runCatching {
                    val shareUrl = QrCodeGenerator.buildShareUrl(cfg)
                    QrCodeGenerator.renderBitmap(shareUrl, sizePx)
                }.getOrNull()
            }
            if (bitmap != null) {
                imgQrCode.setImageBitmap(bitmap)
            }
        }
    }

    private fun readFormConfig(autoStart: Boolean): BridgeConfig {
        return BridgeConfig(
            brokerUrl = edtBrokerUrl.text.toString().trim().ifBlank { BridgeConfig.DEFAULT_BROKER },
            username = edtUsername.text.toString().trim(),
            password = edtPassword.text.toString(),
            roomId = BridgeConfig.sanitizeRoomId(edtRoomId.text.toString()),
            pin = edtPin.text.toString().trim(),
            autoStart = autoStart
        )
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    1001
                )
            }
        }
    }

    companion object {
        private val PAIR_HEX_REGEX = Regex("^[0-9A-F]{6}$")
    }
}
