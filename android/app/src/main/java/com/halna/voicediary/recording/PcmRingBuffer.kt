package com.halna.voicediary.recording

/**
 * Fixed-capacity byte ring buffer for seamless audio segment pre-roll overlap.
 * Guarantees 0ms gaps and prevents cutting off syllables at segment boundaries.
 */
class PcmRingBuffer(private val capacityBytes: Int) {
    private val buf = ByteArray(capacityBytes)
    private var writePos = 0
    private var filled = 0

    fun write(src: ByteArray, offset: Int = 0, length: Int = src.size) {
        if (length <= 0 || capacityBytes <= 0) return
        var srcPos = offset
        var remaining = length
        if (remaining >= capacityBytes) {
            // Only keep the tail capacityBytes
            srcPos += (remaining - capacityBytes)
            System.arraycopy(src, srcPos, buf, 0, capacityBytes)
            writePos = 0
            filled = capacityBytes
            return
        }
        while (remaining > 0) {
            val chunk = minOf(remaining, capacityBytes - writePos)
            System.arraycopy(src, srcPos, buf, writePos, chunk)
            writePos = (writePos + chunk) % capacityBytes
            srcPos += chunk
            remaining -= chunk
            filled = minOf(capacityBytes, filled + chunk)
        }
    }

    /**
     * Returns the most recent bytes (up to capacityBytes) in chronological order.
     */
    fun snapshot(): ByteArray {
        if (filled == 0) return ByteArray(0)
        val out = ByteArray(filled)
        if (filled < capacityBytes) {
            System.arraycopy(buf, 0, out, 0, filled)
        } else {
            val firstPart = capacityBytes - writePos
            System.arraycopy(buf, writePos, out, 0, firstPart)
            if (writePos > 0) {
                System.arraycopy(buf, 0, out, firstPart, writePos)
            }
        }
        return out
    }

    fun clear() {
        buf.fill(0)
        writePos = 0
        filled = 0
    }
}

/**
 * Lightweight 1-pole high-pass filter (~85Hz cutoff at 16kHz sample rate) to attenuate
 * breath puffs, wind rumble, and low-frequency door-slam thumps while preserving voice clarity.
 */
class VoiceHighPassFilter(private val alpha: Float = 0.967f) {
    private var prevIn = 0f
    private var prevOut = 0f

    fun processInPlace(samples: ShortArray, count: Int) {
        var xPrev = prevIn
        var yPrev = prevOut
        for (i in 0 until count) {
            val x = samples[i].toFloat()
            val y = alpha * (yPrev + x - xPrev)
            xPrev = x
            yPrev = y
            samples[i] = y.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        prevIn = xPrev
        prevOut = yPrev
    }

    fun reset() {
        prevIn = 0f
        prevOut = 0f
    }
}
