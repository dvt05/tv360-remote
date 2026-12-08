package com.tv360.bridge

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.util.Base64
import java.util.Locale

/**
 * Tạo đường dẫn cấu hình chia sẻ khớp Web `decodeShareConfig()` và render ảnh QR sắc nét cho màn hình TV.
 */
object QrCodeGenerator {

    const val WEB_REMOTE_BASE_URL = "https://dvt05.github.io/tv360-remote/"
    private const val EMQX_PUBLIC_BROKER = "wss://broker.emqx.io:8084/mqtt"
    private const val HIVEMQ_PUBLIC_BROKER = "wss://broker.hivemq.com:8884/mqtt"
    private const val DEFAULT_DEVICE_NAME = "Box Viettel TV360"

    fun resolveBrokerPreset(brokerUrl: String): String {
        return when (brokerUrl.trim()) {
            EMQX_PUBLIC_BROKER -> "emqx-public"
            HIVEMQ_PUBLIC_BROKER -> "hivemq-public"
            else -> "custom"
        }
    }

    /**
     * Đóng gói cấu hình kết nối thành URL `#cfg=<base64url>` cho điện thoại quét QR.
     * Luôn ép `pw = ""` để không bao giờ lộ mật khẩu Broker riêng lên màn hình TV.
     */
    fun buildShareUrl(cfg: BridgeConfig): String {
        val cleanBroker = cfg.brokerUrl.trim()
        val preset = resolveBrokerPreset(cleanBroker)

        val json = buildString {
            append("{\"b\":\"").append(escapeJsonString(preset)).append('"')
            append(",\"u\":\"").append(escapeJsonString(cleanBroker)).append('"')
            append(",\"un\":\"").append(escapeJsonString(cfg.username)).append('"')
            append(",\"pw\":\"\"")
            append(",\"r\":\"").append(escapeJsonString(cfg.roomId)).append('"')
            append(",\"p\":\"").append(escapeJsonString(cfg.pin)).append('"')
            append(",\"n\":\"").append(escapeJsonString(DEFAULT_DEVICE_NAME)).append('"')
            append('}')
        }

        val encoded = Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(json.toByteArray(Charsets.UTF_8))
        return "$WEB_REMOTE_BASE_URL#cfg=$encoded"
    }

    /**
     * Render [content] thành Bitmap đen trên nền trắng (`RGB_565`) tối ưu cho camera điện thoại chụp từ TV.
     */
    fun renderBitmap(content: String, sizePx: Int = 360): Bitmap {
        val safeSize = sizePx.coerceAtLeast(64)
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, safeSize, safeSize, hints)
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                pixels[rowOffset + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }

    private fun escapeJsonString(value: String): String {
        val sb = StringBuilder(value.length + 8)
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }
}
