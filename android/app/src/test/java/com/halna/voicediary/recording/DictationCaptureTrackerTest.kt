package com.halna.voicediary.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DictationCaptureTrackerTest {

    @Test
    fun ignoresManualTypingWhenMicNotSilenced() {
        val tracker = DictationCaptureTracker(selfPackage = "com.halna.voicediary")
        tracker.updateMicState(recording = true, silenced = false, enabled = true, nowMs = 1000L)
        assertNull(tracker.onTextChanged("com.tencent.mm", "", "普通手动打字", isPassword = false, nowMs = 2000L))
        assertNull(tracker.flushIfIdle(5000L))
    }

    @Test
    fun capturesStreamingVoiceInputAndInstantSendFlush() {
        val tracker = DictationCaptureTracker(selfPackage = "com.halna.voicediary")
        tracker.updateMicState(recording = true, silenced = true, enabled = true, nowMs = 1000L)

        // Streaming partial updates in WeChat
        assertNull(tracker.onTextChanged("com.tencent.mm", "", "晚上", isPassword = false, nowMs = 1500L))
        assertNull(tracker.onTextChanged("com.tencent.mm", "晚上", "晚上记得买牛奶", isPassword = false, nowMs = 2200L))

        // User releases mic and immediately hits Send (EditText clears to empty)
        tracker.updateMicState(recording = true, silenced = false, enabled = true, nowMs = 2500L)
        val captured = tracker.onTextChanged("com.tencent.mm", "晚上记得买牛奶", "", isPassword = false, nowMs = 2700L)
        assertEquals("晚上记得买牛奶", captured?.text)
        assertEquals("com.tencent.mm", captured?.sourcePackage)
    }

    @Test
    fun capturesDelayedCloudAsrCommitAfterMicRelease() {
        val tracker = DictationCaptureTracker(selfPackage = "com.halna.voicediary")
        tracker.updateMicState(recording = true, silenced = true, enabled = true, nowMs = 1000L)
        tracker.updateMicState(recording = true, silenced = false, enabled = true, nowMs = 4000L)

        // Cloud ASR commits text 1.5s after mic release, appending onto an existing draft
        assertNull(tracker.onTextChanged("com.tencent.mobileqq", "哈喽，", "哈喽，明天十点一起吃饭吗", isPassword = false, nowMs = 5500L))
        val captured = tracker.flushIfIdle(7500L)
        assertEquals("明天十点一起吃饭吗", captured?.text)
    }

    @Test
    fun excludesPasswordFieldsAndSelfPackage() {
        val tracker = DictationCaptureTracker(selfPackage = "com.halna.voicediary")
        tracker.updateMicState(recording = true, silenced = true, enabled = true, nowMs = 1000L)

        assertNull(tracker.onTextChanged("com.bank.app", "", "MySecret123", isPassword = true, nowMs = 1500L))
        assertNull(tracker.flushPending(4000L))

        assertNull(tracker.onTextChanged("com.halna.voicediary", "", "http://192.168.6.99:8765", isPassword = false, nowMs = 2000L))
        assertNull(tracker.flushPending(5000L))
    }

    @Test
    fun deduplicatesRepeatedFlushesWithinWindow() {
        val tracker = DictationCaptureTracker(selfPackage = "com.halna.voicediary")
        tracker.updateMicState(recording = true, silenced = true, enabled = true, nowMs = 1000L)
        tracker.onTextChanged("com.tencent.mm", "", "记得拿快递", isPassword = false, nowMs = 1500L)
        tracker.updateMicState(recording = true, silenced = false, enabled = true, nowMs = 2000L)
        val first = tracker.flushIfIdle(4000L)
        assertEquals("记得拿快递", first?.text)

        tracker.onTextChanged("com.tencent.mm", "", "记得拿快递", isPassword = false, nowMs = 4500L)
        assertNull(tracker.flushIfIdle(6500L))
    }
}
