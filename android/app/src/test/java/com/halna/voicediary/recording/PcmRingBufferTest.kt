package com.halna.voicediary.recording

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class PcmRingBufferTest {

    @Test
    fun ringBufferPreservesChronologicalOverlapAcrossWrapAround() {
        val ring = PcmRingBuffer(8)
        ring.write(byteArrayOf(1, 2, 3, 4))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), ring.snapshot())

        ring.write(byteArrayOf(5, 6, 7, 8, 9, 10))
        assertArrayEquals(byteArrayOf(3, 4, 5, 6, 7, 8, 9, 10), ring.snapshot())

        ring.write(byteArrayOf(11, 12, 13, 14, 15, 16, 17, 18, 19, 20))
        assertArrayEquals(byteArrayOf(13, 14, 15, 16, 17, 18, 19, 20), ring.snapshot())
    }

    @Test
    fun highPassFilterAttenuatesLowFrequencyRumbleMoreThanSpeech() {
        val sampleRate = 16000.0
        val count = 1600 // 100ms

        // 30Hz door-slam / breath rumble
        val low = ShortArray(count) { i ->
            (10000.0 * sin(2.0 * PI * 30.0 * i / sampleRate)).toInt().toShort()
        }
        val hpfLow = VoiceHighPassFilter()
        hpfLow.processInPlace(low, count)
        val lowRms = rms(low, count / 2, count)

        // 800Hz speech formant
        val voice = ShortArray(count) { i ->
            (10000.0 * sin(2.0 * PI * 800.0 * i / sampleRate)).toInt().toShort()
        }
        val hpfVoice = VoiceHighPassFilter()
        hpfVoice.processInPlace(voice, count)
        val voiceRms = rms(voice, count / 2, count)

        assertTrue("30Hz rumble should be strongly attenuated ($lowRms)", lowRms < 3500.0)
        assertTrue("800Hz voice should be preserved ($voiceRms)", voiceRms > 6000.0)
        assertEquals(count, low.size)
    }

    private fun rms(samples: ShortArray, from: Int, to: Int): Double {
        var sum = 0.0
        for (i in from until to) {
            val v = samples[i].toDouble()
            sum += v * v
        }
        return kotlin.math.sqrt(sum / (to - from))
    }
}
