package com.halna.voicediary.recording

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream

/**
 * Encodes a raw 16-bit little-endian mono PCM file into a standard MPEG-4 AAC (.m4a) file
 * using Android's built-in MediaCodec + MediaMuxer (zero native bloat, ~50-120ms for 2 min audio).
 */
object PcmToM4aEncoder {

    private const val MIME_AAC = MediaFormat.MIMETYPE_AUDIO_AAC
    private const val TIMEOUT_US = 10_000L

    fun encode(
        pcmFile: File,
        outM4aFile: File,
        sampleRate: Int = 16000,
        channelCount: Int = 1,
        bitRate: Int = 32000
    ) {
        val format = MediaFormat.createAudioFormat(MIME_AAC, sampleRate, channelCount).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }

        val codec = MediaCodec.createEncoderByType(MIME_AAC)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var audioTrackIndex = -1

        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            muxer = MediaMuxer(outM4aFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val bufferInfo = MediaCodec.BufferInfo()
            val readBuf = ByteArray(4096)
            var inputDone = false
            var outputDone = false
            var totalBytesFed = 0L
            val bytesPerSampleFrame = channelCount * 2

            BufferedInputStream(FileInputStream(pcmFile), 16384).use { input ->
                while (!outputDone) {
                    if (!inputDone) {
                        val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                        if (inIndex >= 0) {
                            val inBuf = codec.getInputBuffer(inIndex)
                            if (inBuf != null) {
                                inBuf.clear()
                                val maxRead = minOf(readBuf.size, inBuf.remaining()) and 1.inv()
                                val read = input.read(readBuf, 0, maxRead)
                                val ptsUs = (totalBytesFed / bytesPerSampleFrame) * 1_000_000L / sampleRate
                                if (read < 0) {
                                    codec.queueInputBuffer(
                                        inIndex,
                                        0,
                                        0,
                                        ptsUs,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputDone = true
                                } else if (read > 0) {
                                    inBuf.put(readBuf, 0, read)
                                    codec.queueInputBuffer(inIndex, 0, read, ptsUs, 0)
                                    totalBytesFed += read
                                } else {
                                    codec.queueInputBuffer(inIndex, 0, 0, ptsUs, 0)
                                }
                            }
                        }
                    }

                    var drainMore = true
                    while (drainMore) {
                        val outIndex = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                        when {
                            outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                                drainMore = false
                            }
                            outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                if (!muxerStarted) {
                                    audioTrackIndex = muxer.addTrack(codec.outputFormat)
                                    muxer.start()
                                    muxerStarted = true
                                }
                            }
                            outIndex >= 0 -> {
                                val outBuf = codec.getOutputBuffer(outIndex)
                                val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                if (!isConfig && bufferInfo.size > 0 && outBuf != null && muxerStarted) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    muxer.writeSampleData(audioTrackIndex, outBuf, bufferInfo)
                                }
                                codec.releaseOutputBuffer(outIndex, false)
                                if (isEos) {
                                    outputDone = true
                                    drainMore = false
                                }
                            }
                            else -> drainMore = false
                        }
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            if (muxer != null) {
                if (muxerStarted) {
                    runCatching { muxer.stop() }
                }
                runCatching { muxer.release() }
            }
        }
    }
}
