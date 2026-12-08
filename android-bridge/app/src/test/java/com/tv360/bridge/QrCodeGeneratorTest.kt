package com.tv360.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class QrCodeGeneratorTest {

    private fun decodeCfgPayload(url: String): Map<String, String> {
        val prefix = "https://dvt05.github.io/tv360-remote/#cfg="
        assertTrue("Expected share URL to start with $prefix, got: $url", url.startsWith(prefix))
        val encoded = url.removePrefix(prefix)
        assertFalse("Base64URL payload must not contain padding '='", encoded.contains('='))
        assertFalse("Base64URL payload must not contain '+'", encoded.contains('+'))
        assertFalse("Base64URL payload must not contain '/'", encoded.contains('/'))

        val jsonBytes = Base64.getUrlDecoder().decode(encoded)
        val json = String(jsonBytes, Charsets.UTF_8)
        return parseFlatJsonStringObject(json)
    }

    /**
     * Pure-Kotlin RFC-8259 flat JSON string-object parser so unit tests run identically
     * on bare JVM + android.jar without Android's unmocked org.json Stub! exception.
     */
    private fun parseFlatJsonStringObject(json: String): Map<String, String> {
        var idx = 0
        fun skipWs() {
            while (idx < json.length && json[idx].isWhitespace()) idx++
        }
        fun readString(): String {
            assertEquals('"', json[idx])
            idx++
            val sb = StringBuilder()
            while (idx < json.length) {
                val c = json[idx++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        assertTrue("Truncated JSON escape", idx < json.length)
                        when (val esc = json[idx++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = json.substring(idx, idx + 4)
                                idx += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> error("Unsupported JSON escape \\$esc")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            error("Unterminated JSON string")
        }

        skipWs()
        assertEquals('{', json[idx++])
        val result = LinkedHashMap<String, String>()
        skipWs()
        if (idx < json.length && json[idx] == '}') {
            idx++
            skipWs()
            assertEquals(json.length, idx)
            return result
        }
        while (true) {
            skipWs()
            val key = readString()
            skipWs()
            assertEquals(':', json[idx++])
            skipWs()
            val value = readString()
            result[key] = value
            skipWs()
            when (json[idx++]) {
                ',' -> continue
                '}' -> break
                else -> error("Expected ',' or '}' in JSON object at index ${idx - 1}")
            }
        }
        skipWs()
        assertEquals(json.length, idx)
        return result
    }

    @Test
    fun buildShareUrlMapsPresetsAndStripsPrivateBrokerPassword() {
        val emqxCfg = BridgeConfig(
            brokerUrl = "wss://broker.emqx.io:8084/mqtt",
            username = "",
            password = "should-never-leak-emqx",
            roomId = "tv360-4829",
            pin = "654321",
            autoStart = true
        )
        val emqxMap = decodeCfgPayload(QrCodeGenerator.buildShareUrl(emqxCfg))
        assertEquals("emqx-public", emqxMap["b"])
        assertEquals("wss://broker.emqx.io:8084/mqtt", emqxMap["u"])
        assertEquals("", emqxMap["un"])
        assertEquals("", emqxMap["pw"])
        assertEquals("tv360-4829", emqxMap["r"])
        assertEquals("654321", emqxMap["p"])
        assertEquals("Box Viettel TV360", emqxMap["n"])

        val hiveCfg = BridgeConfig(
            brokerUrl = "wss://broker.hivemq.com:8884/mqtt",
            username = "",
            password = "should-never-leak-hive",
            roomId = "tv360-9001",
            pin = "112233",
            autoStart = true
        )
        val hiveMap = decodeCfgPayload(QrCodeGenerator.buildShareUrl(hiveCfg))
        assertEquals("hivemq-public", hiveMap["b"])
        assertEquals("wss://broker.hivemq.com:8884/mqtt", hiveMap["u"])
        assertEquals("", hiveMap["pw"])
        assertEquals("tv360-9001", hiveMap["r"])
        assertEquals("112233", hiveMap["p"])

        val customCfg = BridgeConfig(
            brokerUrl = "wss://private.example.hivemq.cloud:8884/mqtt",
            username = "gia-dinh-viet",
            password = "super-secret-broker-password",
            roomId = "tv360-7788",
            pin = "998877",
            autoStart = true
        )
        val customUrl = QrCodeGenerator.buildShareUrl(customCfg)
        val customMap = decodeCfgPayload(customUrl)
        assertEquals("custom", customMap["b"])
        assertEquals("wss://private.example.hivemq.cloud:8884/mqtt", customMap["u"])
        assertEquals("gia-dinh-viet", customMap["un"])
        assertEquals("", customMap["pw"])
        assertEquals("tv360-7788", customMap["r"])
        assertEquals("998877", customMap["p"])
        assertEquals("Box Viettel TV360", customMap["n"])
        assertFalse(customUrl.contains("super-secret-broker-password"))
    }

    @Test
    fun buildShareUrlEscapesSpecialCharactersAndUtf8Cleanly() {
        val specialCfg = BridgeConfig(
            brokerUrl = "  wss://custom.broker.vn:8884/mqtt  ",
            username = "user\"with\\slash\nline",
            password = "secret\"123",
            roomId = "tv360-1010",
            pin = "246810",
            autoStart = false
        )
        val decoded = decodeCfgPayload(QrCodeGenerator.buildShareUrl(specialCfg))
        assertEquals("custom", decoded["b"])
        assertEquals("wss://custom.broker.vn:8884/mqtt", decoded["u"])
        assertEquals("user\"with\\slash\nline", decoded["un"])
        assertEquals("", decoded["pw"])
        assertEquals("tv360-1010", decoded["r"])
        assertEquals("246810", decoded["p"])
    }
}
