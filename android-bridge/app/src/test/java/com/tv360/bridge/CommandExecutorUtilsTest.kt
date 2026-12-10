package com.tv360.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandExecutorUtilsTest {

    @Test
    fun stripVietnameseDiacriticsHandlesAllTonesAndStrokeD() {
        assertEquals(
            "Thoi su VTV1 hom nay 100%",
            CommandExecutor.stripVietnameseDiacritics("Thời sự VTV1 hôm nay 100%")
        )
        assertEquals(
            "Da Nang dep lam doi nui",
            CommandExecutor.stripVietnameseDiacritics("Đà Nẵng đẹp lắm đồi núi")
        )
        assertEquals(
            "DAC BIET dac loc D d",
            CommandExecutor.stripVietnameseDiacritics("ĐẶC BIỆT đắc lộc Đ đ")
        )
        assertEquals(
            "aA eE iI oO uU yY",
            CommandExecutor.stripVietnameseDiacritics("ăĂ êÊ ỉỈ ơƠ ưƯ ỳÝ")
        )
        assertEquals(
            "Nhac Bolero xua & cai luong Ho Quang",
            CommandExecutor.stripVietnameseDiacritics("Nhạc Bolero xưa & cải lương Hồ Quảng")
        )
    }

    @Test
    fun buildAdbTextCommandEscapesSpacesQuotesPercentAndControlCharsSafely() {
        assertEquals(
            "input text 'Thoi%ssu%sVTV1%shom%snay%s100%' && input keyevent 66",
            CommandExecutor.buildAdbTextCommand("Thời sự VTV1 hôm nay 100%", submit = true)
        )
        assertEquals(
            "input text 'Thoi%ssu%sVTV1%shom%snay%s100%'",
            CommandExecutor.buildAdbTextCommand("  Thời\r\nsự  VTV1 hôm nay 100%  ", submit = false)
        )
        assertEquals(
            "input text 'don'\\''t%s\$(rm%s-rf);%secho%s'\\''hi'\\'''",
            CommandExecutor.buildAdbTextCommand("don't $(rm -rf); echo 'hi'", submit = false)
        )
        // Literal "%s" must not be collapsed into a space by Android `input text`
        assertEquals(
            "input text '50%' && input text 's%soff'",
            CommandExecutor.buildAdbTextCommand("50%s off", submit = false)
        )
        assertNull(CommandExecutor.buildAdbTextCommand("   \r\n  ", submit = true))
    }

    @Test
    fun android10PlusBalWarningAndAdbFallbackPreferenceBehaveExplicitly() {
        assertFalse(CommandExecutor.shouldPreferAdbBeforeStartActivity(28))
        assertTrue(CommandExecutor.shouldPreferAdbBeforeStartActivity(29))
        assertTrue(CommandExecutor.shouldPreferAdbBeforeStartActivity(34))

        assertEquals("Intent HOME", CommandExecutor.formatIntentLaunchDetail("Intent HOME", 28))
        val api29Home = CommandExecutor.formatIntentLaunchDetail("Intent HOME", 29)
        assertTrue(api29Home.startsWith("Intent HOME"))
        assertTrue(api29Home.contains("Android 10+"))
        assertTrue(api29Home.contains("Remote v2"))
    }

    @Test
    fun overlayPermissionExemptsAndroid10PlusBalWarningAndAdbPreCheck() {
        assertFalse(CommandExecutor.shouldPreferAdbBeforeStartActivity(34, overlayGranted = true))
        assertTrue(CommandExecutor.shouldPreferAdbBeforeStartActivity(34, overlayGranted = false))

        val exemptDetail = CommandExecutor.formatIntentLaunchDetail("Intent mở YouTube: VTV1", 34, overlayGranted = true)
        assertFalse("Overlay-exempt launch should not warn", exemptDetail.contains("⚠️"))
        assertTrue(exemptDetail.contains("vượt chạy ngầm"))

        val blockedWarning = CommandExecutor.formatIntentLaunchDetail("Intent mở YouTube: VTV1", 34, overlayGranted = false)
        assertTrue(blockedWarning.contains("Hiển thị trên ứng dụng khác"))
    }
}
