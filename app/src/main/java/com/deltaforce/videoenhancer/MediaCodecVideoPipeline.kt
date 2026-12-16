package com.deltaforce.videoenhancer

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Synchronous hardware MediaCodec pipeline for CPGA-Net video enhancement.
 *
 * Decoded YUV frames are enhanced on the LiteRT GPU, then queued to a hardware
 * AVC encoder using the decoder's original presentationTimeUs. Audio packets
 * are remuxed unchanged after video encoding. Output is an app-private MP4;
 * the caller can publish/copy it to MediaStore after successful completion.
 */
class MediaCodecVideoPipeline(
    context: Context,
    private val engine: CpgaNetEngine
) {
    private val appContext = context.applicationContext
    private val cancelled = AtomicBoolean(false)

    data class Progress(
        val processedFrames: Long,
        val durationUs: Long,
        val percent: Int
    )

    fun cancel() {
        cancelled.set(true)
    }

    fun export(
        inputUri: Uri,
        onProgress: (Progress) -> Unit = {}
    ): File {
        cancelled.set(false)
        val extractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var outputFile: File? = null
        var muxerStarted = false

        try {
            extractor.setDataSource(appContext, inputUri, null)
            val videoTrack = findTrack(extractor, "video/")
            require(videoTrack >= 0) { "Video track tidak ditemukan" }
            val sourceFormat = extractor.getTrackFormat(videoTrack)
            val mime = sourceFormat.getString(MediaFormat.KEY_MIME)
                ?: error("Format video tidak dikenal")
            val width = sourceFormat.getInteger(MediaFormat.KEY_WIDTH)
            val height = sourceFormat.getInteger(MediaFormat.KEY_HEIGHT)
            require(width >= 2 && height >= 2 && width % 2 == 0 && height % 2 == 0) {
                "Ukuran video harus genap dan minimal 2 piksel"
            }
            val durationUs = if (sourceFormat.containsKey(MediaFormat.KEY_DURATION)) {
                sourceFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L
            val frameRate = if (sourceFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                sourceFormat.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 60)
            } else 30
            val sourceBitrate = if (sourceFormat.containsKey(MediaFormat.KEY_BIT_RATE)) {
                sourceFormat.getInteger(MediaFormat.KEY_BIT_RATE)
            } else width * height * 5
            val outputBitrate = sourceBitrate.coerceIn(1_000_000, 40_000_000)

            extractor.selectTrack(videoTrack)
            val decoderName = findCodec(mime, false)
            decoder = MediaCodec.createByCodecName(decoderName)
            // Keep extractor-provided csd-0/csd-1 codec initialization data.
            sourceFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            decoder.configure(sourceFormat, null, null, 0)
            decoder.start()

            val encoderMime = MediaFormat.MIMETYPE_VIDEO_AVC
            val encoderName = findCodec(encoderMime, true)
            encoder = MediaCodec.createByCodecName(encoderName)
            val encoderFormat = MediaFormat.createVideoFormat(encoderMime, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                )
                setInteger(MediaFormat.KEY_BIT_RATE, outputBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                if (Build.VERSION.SDK_INT >= QualityApi.API_QUALITY) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                }
            }
            encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            val decoderCodec = decoder ?: error("Decoder gagal dibuat")
            val encoderCodec = encoder ?: error("Encoder gagal dibuat")

            val audioTrack = try {
                audioExtractor.setDataSource(appContext, inputUri, null)
                findTrack(audioExtractor, "audio/").also { track ->
                    if (track >= 0) audioExtractor.selectTrack(track)
                }
            } catch (_: Exception) {
                -1
            }

            outputFile = File(
                appContext.cacheDir,
                "enhanced_${System.currentTimeMillis()}.mp4"
            )
            muxer = MediaMuxer(
                outputFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            if (sourceFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                val rotation = sourceFormat.getInteger(MediaFormat.KEY_ROTATION)
                if (rotation == 90 || rotation == 180 || rotation == 270) {
                    muxer.setOrientationHint(rotation)
                }
            }
            val outputMuxer = muxer ?: error("Muxer gagal dibuat")
            var audioMuxerTrack = -1
            val audioFormat = if (audioTrack >= 0) {
                audioExtractor.getTrackFormat(audioTrack).also {
                    audioMuxerTrack = muxer.addTrack(it)
                }
            } else null

            val frameProcessor = CpgaNetFrameProcessor(engine)
            val decoderInfo = MediaCodec.BufferInfo()
            val encoderInfo = MediaCodec.BufferInfo()
            var inputEos = false
            var decoderEos = false
            var encoderEos = false
            var videoMuxerTrack = -1
            var processedFrames = 0L
            var muxerStartedLocal = false

            fun drainEncoder(timeoutUs: Long) {
                var outputIndex = encoderCodec.dequeueOutputBuffer(encoderInfo, timeoutUs)
                while (outputIndex >= 0 ||
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                ) {
                    if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        check(!muxerStartedLocal) {
                            "Encoder mengubah format lebih dari sekali"
                        }
                        videoMuxerTrack = outputMuxer.addTrack(encoderCodec.outputFormat)
                        outputMuxer.start()
                        muxerStartedLocal = true
                        muxerStarted = true
                    } else {
                        val encodedBuffer = encoderCodec.getOutputBuffer(outputIndex)
                        if (encoderInfo.size > 0) {
                            check(muxerStartedLocal && videoMuxerTrack >= 0) {
                                "Muxer belum siap menerima frame"
                            }
                            val buffer = encodedBuffer
                                ?: error("Encoder output buffer tidak tersedia")
                            buffer.position(encoderInfo.offset)
                            buffer.limit(encoderInfo.offset + encoderInfo.size)
                            outputMuxer.writeSampleData(videoMuxerTrack, buffer, encoderInfo)
                        }
                        val outputEos = encoderInfo.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        encoderCodec.releaseOutputBuffer(outputIndex, false)
                        if (outputEos) encoderEos = true
                    }
                    if (encoderEos) return
                    outputIndex = encoderCodec.dequeueOutputBuffer(encoderInfo, 0L)
                }
            }

            fun awaitEncoderInputIndex(): Int {
                while (true) {
                    check(!cancelled.get()) { "Ekspor dibatalkan" }
                    val index = encoderCodec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) return index
                    // Drain output while waiting; otherwise a full encoder output
                    // queue can deadlock the producer before another input is available.
                    drainEncoder(0L)
                }
            }

            while (!encoderEos) {
                check(!cancelled.get()) { "Ekspor dibatalkan" }

                if (!inputEos) {
                    val inputIndex = decoderCodec.dequeueInputBuffer(TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = decoderCodec.getInputBuffer(inputIndex)
                            ?: error("Decoder input buffer tidak tersedia")
                        inputBuffer.clear()
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            decoderCodec.queueInputBuffer(
                                inputIndex, 0, 0, 0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEos = true
                        } else {
                            val pts = extractor.sampleTime
                            decoderCodec.queueInputBuffer(inputIndex, 0, sampleSize, pts, 0)
                            extractor.advance()
                        }
                    }
                }

                if (!decoderEos) {
                    val outputIndex = decoderCodec.dequeueOutputBuffer(decoderInfo, TIMEOUT_US)
                    when {
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val actual = decoderCodec.outputFormat
                            val actualWidth = actual.getInteger(MediaFormat.KEY_WIDTH)
                            val actualHeight = actual.getInteger(MediaFormat.KEY_HEIGHT)
                            require(actualWidth == width && actualHeight == height) {
                                "Decoder mengubah ukuran frame; jalur YUV langsung tidak dapat dipakai"
                            }
                        }
                        outputIndex >= 0 -> {
                            val isEos = decoderInfo.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            val hasFrame = decoderInfo.size > 0
                            if (hasFrame) {
                                val sourceImage = decoderCodec.getOutputImage(outputIndex)
                                    ?: error("Decoder tidak menyediakan Image YUV")
                                val encoderInputIndex = awaitEncoderInputIndex()
                                val destinationImage = encoderCodec.getInputImage(encoderInputIndex)
                                    ?: error("Encoder tidak menyediakan Image YUV")
                                try {
                                    frameProcessor.enhance(sourceImage, destinationImage)
                                } finally {
                                    destinationImage.close()
                                    sourceImage.close()
                                }
                                encoderCodec.queueInputBuffer(
                                    encoderInputIndex,
                                    0,
                                    width * height * 3 / 2,
                                    decoderInfo.presentationTimeUs,
                                    if (isEos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                                )
                                processedFrames++
                                val percent = if (durationUs > 0L) {
                                    ((decoderInfo.presentationTimeUs * 100L) / durationUs)
                                        .toInt().coerceIn(0, 99)
                                } else 0
                                onProgress(Progress(processedFrames, durationUs, percent))
                            } else if (isEos) {
                                val encoderInputIndex = awaitEncoderInputIndex()
                                encoderCodec.queueInputBuffer(
                                    encoderInputIndex, 0, 0,
                                    decoderInfo.presentationTimeUs,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                            }
                            decoderCodec.releaseOutputBuffer(outputIndex, false)
                            if (isEos) decoderEos = true
                        }
                    }
                }

                drainEncoder(0L)
            }

            while (!encoderEos) drainEncoder(TIMEOUT_US)
            check(processedFrames > 0L) { "Tidak ada frame video yang berhasil diproses" }
            check(muxerStarted) { "Encoder tidak menghasilkan format output" }

            if (audioTrack >= 0 && audioMuxerTrack >= 0) {
                copyAudioTrack(
                    audioExtractor,
                    muxer,
                    audioMuxerTrack,
                    audioFormat ?: error("Format audio tidak tersedia")
                )
            }
            onProgress(Progress(processedFrames, durationUs, 100))
            return outputFile
        } catch (error: Exception) {
            outputFile?.delete()
            throw error
        } finally {
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
            }
            try { muxer?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            extractor.release()
            audioExtractor.release()
        }
    }

    private fun awaitEncoderInput(encoder: MediaCodec): Int {
        while (true) {
            check(!cancelled.get()) { "Ekspor dibatalkan" }
            val index = encoderCodec.dequeueInputBuffer(TIMEOUT_US)
            if (index >= 0) return index
        }
    }

    private fun copyAudioTrack(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        muxerTrack: Int,
        format: MediaFormat
    ) {
        val maxInput = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
        } else 256 * 1024
        val safeCapacity = max(maxInput, 256 * 1024)
        val buffer = ByteBuffer.allocateDirect(safeCapacity)
        val info = MediaCodec.BufferInfo()
        while (true) {
            check(!cancelled.get()) { "Ekspor dibatalkan" }
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            info.set(0, size, extractor.sampleTime, 0)
            buffer.position(0)
            buffer.limit(size)
            outputMuxer.writeSampleData(muxerTrack, buffer, info)
            extractor.advance()
        }
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Int {
        for (index in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
            if (mime?.startsWith(prefix) == true) return index
        }
        return -1
    }

    private fun findCodec(mime: String, encoder: Boolean): String {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val candidates = codecList.codecInfos.filter { info ->
            info.isEncoder == encoder &&
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                info.getCapabilitiesForType(mime).colorFormats.contains(
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                ) &&
                isHardwareCodec(info)
        }
        return candidates.firstOrNull()?.name
            ?: error("Hardware codec YUV 4:2:0 untuk $mime tidak tersedia")
    }

    private fun isHardwareCodec(info: android.media.MediaCodecInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated
        } else {
            val name = info.name.lowercase()
            !name.contains("google") && !name.contains("software") && !name.startsWith("c2.android")
        }
    }

    private object QualityApi {
        const val API_QUALITY = 21
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
    }
}
