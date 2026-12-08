package com.halna.voicediary.recording

/**
 * Pure, privacy-safe state machine that captures text committed by Android voice-input IMEs
 * ONLY while Voice Diary is actively recording and Android has silenced its background mic
 * (`isClientSilenced == true`, plus a brief post-release commit window for cloud ASR).
 *
 * - Normal manual typing (when mic is NOT silenced) is completely ignored.
 * - Password fields are strictly excluded and clear any pending buffer.
 * - Handles streaming partial updates, batch commits after mic release, and instant-send
 *   clearing (e.g., tapping Send in WeChat/QQ right after dictating).
 */
class DictationCaptureTracker(
    private val selfPackage: String,
    private val postSilenceWindowMs: Long = 6_000L,
    private val idleFlushDelayMs: Long = 1_800L,
    private val dedupeWindowMs: Long = 12_000L
) {
    data class CapturedDictation(
        val text: String,
        val sourcePackage: String,
        val startedMs: Long,
        val endedMs: Long
    )

    private var captureEnabled: Boolean = true
    private var recordingActive: Boolean = false
    private var micSilenced: Boolean = false
    private var lastMicSilencedAtMs: Long = 0L

    private var activePkg: String = ""
    private var baselineText: String = ""
    private var latestText: String = ""
    private var burstStartedMs: Long = 0L
    private var lastChangeAtMs: Long = 0L
    private var hasPendingBurst: Boolean = false

    private var lastFlushedText: String = ""
    private var lastFlushedPkg: String = ""
    private var lastFlushedAtMs: Long = 0L

    fun updateMicState(
        recording: Boolean,
        silenced: Boolean,
        enabled: Boolean,
        nowMs: Long
    ): CapturedDictation? {
        captureEnabled = enabled
        val wasSilenced = micSilenced
        recordingActive = recording
        micSilenced = recording && silenced
        if (wasSilenced || micSilenced) {
            lastMicSilencedAtMs = nowMs
        }
        if (!recording || !enabled) {
            return flushPending(nowMs)
        }
        return null
    }

    fun isCaptureWindowOpen(nowMs: Long): Boolean {
        if (!captureEnabled || !recordingActive) return false
        if (micSilenced) return true
        return lastMicSilencedAtMs > 0L && (nowMs - lastMicSilencedAtMs) in 0L..postSilenceWindowMs
    }

    fun onTextChanged(
        sourcePackage: String,
        beforeText: String,
        afterText: String,
        isPassword: Boolean,
        nowMs: Long
    ): CapturedDictation? {
        if (isPassword) {
            clearBurst()
            return null
        }
        if (sourcePackage.isBlank() || sourcePackage == selfPackage) {
            return null
        }

        // If the user just tapped Send in chat (EditText cleared to empty) right after a burst,
        // flush the buffered dictated sentence immediately even if the silence window just closed.
        if (hasPendingBurst && sourcePackage == activePkg && afterText.isEmpty() && latestText.isNotEmpty()) {
            return flushPending(nowMs)
        }

        if (!isCaptureWindowOpen(nowMs)) {
            return null
        }

        var flushed: CapturedDictation? = null
        if (hasPendingBurst && sourcePackage != activePkg) {
            flushed = flushPending(nowMs)
        }

        if (!hasPendingBurst) {
            // Only start a new dictation burst when text actually grew or changed meaningfully
            if (afterText.isBlank() || afterText == beforeText) {
                return flushed
            }
            activePkg = sourcePackage
            // If a streaming voice IME emitted its first 1-2 word chars milliseconds before the
            // mic-silenced broadcast arrived, keep the full sentence instead of clipping the prefix.
            baselineText = if (beforeText.length in 1..2 && beforeText.all { it.isLetterOrDigit() } && afterText.startsWith(beforeText)) {
                ""
            } else {
                beforeText
            }
            latestText = afterText
            burstStartedMs = nowMs
            lastChangeAtMs = nowMs
            hasPendingBurst = true
            return flushed
        }

        // Same EditText streaming update (e.g. "我" -> "我想" -> "我想买牛奶")
        latestText = afterText
        lastChangeAtMs = nowMs
        return flushed
    }

    fun onFocusChanged(nowMs: Long): CapturedDictation? {
        if (!hasPendingBurst) return null
        return flushPending(nowMs)
    }

    fun flushIfIdle(nowMs: Long): CapturedDictation? {
        if (!hasPendingBurst) return null
        // Wait while mic is still actively silenced so streaming ASR finishes first
        if (micSilenced && (nowMs - lastChangeAtMs) < idleFlushDelayMs * 2) return null
        if ((nowMs - lastChangeAtMs) < idleFlushDelayMs) return null
        return flushPending(nowMs)
    }

    fun flushPending(nowMs: Long): CapturedDictation? {
        if (!hasPendingBurst) return null
        val pkg = activePkg
        val started = burstStartedMs
        val delta = extractAddedSegment(baselineText, latestText).trim()
        clearBurst()

        if (meaningfulCharCount(delta) < 2) return null
        if (pkg == lastFlushedPkg && (nowMs - lastFlushedAtMs) <= dedupeWindowMs) {
            if (delta == lastFlushedText || lastFlushedText.endsWith(delta)) {
                return null
            }
        }
        lastFlushedText = delta
        lastFlushedPkg = pkg
        lastFlushedAtMs = nowMs
        return CapturedDictation(
            text = delta,
            sourcePackage = pkg,
            startedMs = started,
            endedMs = nowMs.coerceAtLeast(started)
        )
    }

    fun hasPending(): Boolean = hasPendingBurst

    private fun clearBurst() {
        hasPendingBurst = false
        activePkg = ""
        baselineText = ""
        latestText = ""
        burstStartedMs = 0L
        lastChangeAtMs = 0L
    }

    companion object {
        fun extractAddedSegment(baseline: String, latest: String): String {
            if (latest.isEmpty()) return ""
            if (baseline.isEmpty()) return latest
            val minLen = minOf(baseline.length, latest.length)
            var prefix = 0
            while (prefix < minLen && baseline[prefix] == latest[prefix]) {
                prefix++
            }
            var suffix = 0
            val maxSuffix = minLen - prefix
            while (suffix < maxSuffix &&
                baseline[baseline.length - 1 - suffix] == latest[latest.length - 1 - suffix]
            ) {
                suffix++
            }
            val end = (latest.length - suffix).coerceAtLeast(prefix)
            return latest.substring(prefix, end)
        }

        private fun meaningfulCharCount(s: String): Int {
            var count = 0
            for (ch in s) {
                if (ch.isLetterOrDigit()) count++
            }
            return count
        }
    }
}
