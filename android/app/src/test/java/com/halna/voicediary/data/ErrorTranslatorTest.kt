package com.halna.voicediary.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorTranslatorTest {

    @Test
    fun translatesCommonNetworkAndHttpErrorsToPlainChinese() {
        val conn = ErrorTranslator.toFriendlyMessage("ConnectException: Failed to connect to /192.168.6.99:8765")
        assertTrue(conn.contains("连不上"))
        assertFalse(conn.contains("ConnectException"))

        val auth = ErrorTranslator.toFriendlyMessage("上传失败 (401)")
        assertTrue(auth.contains("配对"))
        assertFalse(auth.contains("401"))

        val audio404 = ErrorTranslator.toFriendlyMessage("下载音频失败 (404)")
        assertTrue(audio404.contains("没有可播放的音频"))
        assertFalse(audio404.contains("404"))

        val mp = ErrorTranslator.toFriendlyMessage("播放出错 (what=1, extra=-2147483648)")
        assertTrue(mp.contains("暂时无法播放"))
        assertFalse(mp.contains("what="))
    }
}
