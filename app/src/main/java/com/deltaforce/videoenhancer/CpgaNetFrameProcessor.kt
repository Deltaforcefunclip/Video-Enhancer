package com.deltaforce.videoenhancer

import android.media.Image
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Converts one decoded YUV_420_888 frame to the CPGA-Net tensor contract,
 * runs the GPU model, then maps its low-resolution luminance correction
 * back onto the original-resolution luma plane.
 *
 * Chroma is intentionally not modified. This retains the source frame's
 * original spatial detail and chroma planes instead of upscaling the
 * model's 256x256 RGB output into a low-resolution video.
 */
class CpgaNetFrameProcessor(
    private val engine: CpgaNetEngine
) {
    private val inputTensor = FloatArray(CpgaNetEngine.INPUT_FLOAT_COUNT)
    private val rgbScratch = FloatArray(12)
    private var enhancedLumaBuffer = ByteArray(0)
    private val outputGain = FloatArray(
        CpgaNetEngine.INPUT_WIDTH * CpgaNetEngine.INPUT_HEIGHT
    )

    /**
     * Returns an 8-bit full-resolution luma plane.
     *
     * The caller must keep [image] valid only for the duration of this call
     * and copy the returned luma into the encoder's Y plane before releasing
     * the decoder output buffer.
     */
    @Synchronized
    fun enhanceLuma(image: Image): ByteArray {
        require(image.format == android.graphics.ImageFormat.YUV_420_888) {
            "Decoder harus menghasilkan YUV_420_888"
        }
        val width = image.width
        val height = image.height
        require(width > 0 && height > 0) { "Ukuran frame tidak valid" }

        val planes = image.planes
        require(planes.size >= 3) { "Frame tidak memiliki tiga plane YUV" }
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]

        val yBuffer = yPlane.buffer.duplicate()
        val uBuffer = uPlane.buffer.duplicate()
        val vBuffer = vPlane.buffer.duplicate()
        val yBase = yBuffer.position()
        val uBase = uBuffer.position()
        val vBase = vBuffer.position()

        val cropSize = min(width, height).toFloat()
        val cropLeft = (width - cropSize) * 0.5f
        val cropTop = (height - cropSize) * 0.5f

        buildInputTensor(
            width, height, cropLeft, cropTop, cropSize,
            yBuffer, yBase, yPlane.rowStride, yPlane.pixelStride,
            uBuffer, uBase, uPlane.rowStride, uPlane.pixelStride,
            vBuffer, vBase, vPlane.rowStride, vPlane.pixelStride
        )

        val enhanced = engine.enhance(inputTensor)
        buildGainMap(inputTensor, enhanced)

        if (enhancedLumaBuffer.size != width * height) {
            enhancedLumaBuffer = ByteArray(width * height)
        }
        val output = enhancedLumaBuffer
        for (row in 0 until height) {
            val sourceRow = yBase + row * yPlane.rowStride
            for (column in 0 until width) {
                val sourceIndex = sourceRow + column * yPlane.pixelStride
                val sourceY = yBuffer.get(sourceIndex).toInt() and 0xFF
                // Map the model's square center crop back to its matching source area.
                // Pixels outside the crop use the nearest edge correction.
                val mapX = ((column.toFloat() - cropLeft) / cropSize) *
                    (CpgaNetEngine.INPUT_WIDTH - 1)
                val mapY = ((row.toFloat() - cropTop) / cropSize) *
                    (CpgaNetEngine.INPUT_HEIGHT - 1)
                val gain = sampleGain(
                    mapX.coerceIn(0f, (CpgaNetEngine.INPUT_WIDTH - 1).toFloat()),
                    mapY.coerceIn(0f, (CpgaNetEngine.INPUT_HEIGHT - 1).toFloat())
                )
                // CPGA input conversion uses limited-range YUV (16..235).
                val enhancedY = 16f + (sourceY - 16f).coerceAtLeast(0f) * gain
                output[row * width + column] =
                    enhancedY.toInt().coerceIn(16, 235).toByte()
            }
        }
        return output
    }

    /**
     * Processes a decoded frame and writes the result into a writable encoder
     * input Image. The destination must be YUV_420_888 with matching dimensions.
     * Luma is enhanced by CPGA-Net; U/V chroma is copied without alteration.
     */
    @Synchronized
    fun enhance(source: Image, destination: Image) {
        require(destination.format == android.graphics.ImageFormat.YUV_420_888) {
            "Encoder harus menerima YUV_420_888"
        }
        require(source.width == destination.width && source.height == destination.height) {
            "Ukuran frame decoder dan encoder berbeda"
        }
        val enhancedY = enhanceLuma(source)
        val sourcePlanes = source.planes
        val destinationPlanes = destination.planes
        require(sourcePlanes.size >= 3 && destinationPlanes.size >= 3) {
            "Plane YUV tidak lengkap"
        }
        copyPlane(
            enhancedY, source.width, source.height,
            destinationPlanes[0]
        )
        val cropSize = min(source.width, source.height).toFloat()
        val cropLeft = (source.width - cropSize) * 0.5f
        val cropTop = (source.height - cropSize) * 0.5f
        val chromaWidth = (source.width + 1) / 2
        val chromaHeight = (source.height + 1) / 2
        copyEnhancedChroma(
            sourcePlanes[1], destinationPlanes[1],
            chromaWidth, chromaHeight, source.width,
            cropLeft, cropTop, cropSize
        )
        copyEnhancedChroma(
            sourcePlanes[2], destinationPlanes[2],
            chromaWidth, chromaHeight, source.width,
            cropLeft, cropTop, cropSize
        )
    }

    private fun copyPlane(
        source: ByteArray,
        width: Int,
        height: Int,
        destination: Image.Plane
    ) {
        val buffer = destination.buffer
        val base = buffer.position()
        for (row in 0 until height) {
            val rowOffset = base + row * destination.rowStride
            for (column in 0 until width) {
                buffer.put(
                    rowOffset + column * destination.pixelStride,
                    source[row * width + column]
                )
            }
        }
    }

    /**
     * CPGA-Net raises luma in dark regions. Keeping chroma completely unchanged
     * makes the same color signal represent a smaller fraction of the brighter
     * pixel, which is perceived as washed-out / desaturated video. Scale Cb/Cr
     * around neutral by the local luma gain so original color intensity tracks
     * the automatic exposure correction without introducing a fixed color filter.
     */
    private fun copyEnhancedChroma(
        source: Image.Plane,
        destination: Image.Plane,
        width: Int,
        height: Int,
        lumaWidth: Int,
        cropLeft: Float,
        cropTop: Float,
        cropSize: Float
    ) {
        val sourceBuffer = source.buffer.duplicate()
        val destinationBuffer = destination.buffer
        val sourceBase = sourceBuffer.position()
        val destinationBase = destinationBuffer.position()
        for (row in 0 until height) {
            val sourceRow = sourceBase + row * source.rowStride
            val destinationRow = destinationBase + row * destination.rowStride
            for (column in 0 until width) {
                val lumaX = (column * 2 + 0.5f).coerceAtMost((lumaWidth - 1).toFloat())
                val lumaY = (row * 2 + 0.5f).coerceAtMost((enhancedLumaBuffer.size / lumaWidth - 1).toFloat())
                val mapX = ((lumaX - cropLeft) / cropSize) *
                    (CpgaNetEngine.INPUT_WIDTH - 1)
                val mapY = ((lumaY - cropTop) / cropSize) *
                    (CpgaNetEngine.INPUT_HEIGHT - 1)
                val gain = sampleGain(
                    mapX.coerceIn(0f, (CpgaNetEngine.INPUT_WIDTH - 1).toFloat()),
                    mapY.coerceIn(0f, (CpgaNetEngine.INPUT_HEIGHT - 1).toFloat())
                ).coerceIn(0.75f, 1.65f)
                val offset = column * source.pixelStride
                val original = (sourceBuffer.get(sourceRow + offset).toInt() and 0xFF)
                val adjusted = 128f + (original - 128f) * gain
                destinationBuffer.put(
                    destinationRow + column * destination.pixelStride,
                    adjusted.toInt().coerceIn(16, 240).toByte()
                )
            }
        }
    }

    private fun copyImagePlane(
        source: Image.Plane,
        destination: Image.Plane,
        width: Int,
        height: Int
    ) {
        val sourceBuffer = source.buffer.duplicate()
        val destinationBuffer = destination.buffer
        val sourceBase = sourceBuffer.position()
        val destinationBase = destinationBuffer.position()
        for (row in 0 until height) {
            val sourceRow = sourceBase + row * source.rowStride
            val destinationRow = destinationBase + row * destination.rowStride
            for (column in 0 until width) {
                val value = sourceBuffer.get(sourceRow + column * source.pixelStride)
                destinationBuffer.put(
                    destinationRow + column * destination.pixelStride,
                    value
                )
            }
        }
    }

    private fun buildInputTensor(
        width: Int,
        height: Int,
        cropLeft: Float,
        cropTop: Float,
        cropSize: Float,
        yBuffer: java.nio.ByteBuffer,
        yBase: Int,
        yRowStride: Int,
        yPixelStride: Int,
        uBuffer: java.nio.ByteBuffer,
        uBase: Int,
        uRowStride: Int,
        uPixelStride: Int,
        vBuffer: java.nio.ByteBuffer,
        vBase: Int,
        vRowStride: Int,
        vPixelStride: Int
    ) {
        val targetWidth = CpgaNetEngine.INPUT_WIDTH
        val targetHeight = CpgaNetEngine.INPUT_HEIGHT
        val planeSize = targetWidth * targetHeight

        for (targetY in 0 until targetHeight) {
            val sourceY = cropTop +
                ((targetY + 0.5f) / targetHeight) * cropSize - 0.5f
            for (targetX in 0 until targetWidth) {
                val sourceX = cropLeft +
                    ((targetX + 0.5f) / targetWidth) * cropSize - 0.5f
                sampleRgb(
                    sourceX, sourceY, width, height,
                    yBuffer, yBase, yRowStride, yPixelStride,
                    uBuffer, uBase, uRowStride, uPixelStride,
                    vBuffer, vBase, vRowStride, vPixelStride
                )
                val index = targetY * targetWidth + targetX
                inputTensor[index] = rgbScratch[0]
                inputTensor[planeSize + index] = rgbScratch[1]
                inputTensor[2 * planeSize + index] = rgbScratch[2]
            }
        }
    }

    private fun sampleRgb(
        x: Float,
        y: Float,
        width: Int,
        height: Int,
        yBuffer: java.nio.ByteBuffer,
        yBase: Int,
        yRowStride: Int,
        yPixelStride: Int,
        uBuffer: java.nio.ByteBuffer,
        uBase: Int,
        uRowStride: Int,
        uPixelStride: Int,
        vBuffer: java.nio.ByteBuffer,
        vBase: Int,
        vRowStride: Int,
        vPixelStride: Int
    ) {
        val safeX = x.coerceIn(0f, (width - 1).toFloat())
        val safeY = y.coerceIn(0f, (height - 1).toFloat())
        val floorX = floor(safeX)
        val floorY = floor(safeY)
        val x0 = floorX.toInt()
        val y0 = floorY.toInt()
        val x1 = min(width - 1, x0 + 1)
        val y1 = min(height - 1, y0 + 1)
        val fx = (safeX - floorX).coerceIn(0f, 1f)
        val fy = (safeY - floorY).coerceIn(0f, 1f)

        readRgb(
            x0, y0, 0, yBuffer, yBase, yRowStride, yPixelStride,
            uBuffer, uBase, uRowStride, uPixelStride,
            vBuffer, vBase, vRowStride, vPixelStride
        )
        readRgb(
            x1, y0, 3, yBuffer, yBase, yRowStride, yPixelStride,
            uBuffer, uBase, uRowStride, uPixelStride,
            vBuffer, vBase, vRowStride, vPixelStride
        )
        readRgb(
            x0, y1, 6, yBuffer, yBase, yRowStride, yPixelStride,
            uBuffer, uBase, uRowStride, uPixelStride,
            vBuffer, vBase, vRowStride, vPixelStride
        )
        readRgb(
            x1, y1, 9, yBuffer, yBase, yRowStride, yPixelStride,
            uBuffer, uBase, uRowStride, uPixelStride,
            vBuffer, vBase, vRowStride, vPixelStride
        )

        for (channel in 0..2) {
            val top = rgbScratch[channel] +
                (rgbScratch[3 + channel] - rgbScratch[channel]) * fx
            val bottom = rgbScratch[6 + channel] +
                (rgbScratch[9 + channel] - rgbScratch[6 + channel]) * fx
            rgbScratch[channel] = (top + (bottom - top) * fy).coerceIn(0f, 1f)
        }
    }

    private fun readRgb(
        x: Int,
        y: Int,
        targetOffset: Int,
        yBuffer: java.nio.ByteBuffer,
        yBase: Int,
        yRowStride: Int,
        yPixelStride: Int,
        uBuffer: java.nio.ByteBuffer,
        uBase: Int,
        uRowStride: Int,
        uPixelStride: Int,
        vBuffer: java.nio.ByteBuffer,
        vBase: Int,
        vRowStride: Int,
        vPixelStride: Int
    ) {
        val luma = (yBuffer.get(yBase + y * yRowStride + x * yPixelStride)
            .toInt() and 0xFF).toFloat()
        val chromaX = x / 2
        val chromaY = y / 2
        val u = (uBuffer.get(uBase + chromaY * uRowStride + chromaX * uPixelStride)
            .toInt() and 0xFF).toFloat() - 128f
        val v = (vBuffer.get(vBase + chromaY * vRowStride + chromaX * vPixelStride)
            .toInt() and 0xFF).toFloat() - 128f

        // Standard limited-range BT.601 YUV to RGB conversion.
        val c = max(0f, luma - 16f)
        val red = (1.164383f * c + 1.596027f * v) / 255f
        val green = (1.164383f * c - 0.391762f * u - 0.812968f * v) / 255f
        val blue = (1.164383f * c + 2.017232f * u) / 255f
        rgbScratch[targetOffset] = red.coerceIn(0f, 1f)
        rgbScratch[targetOffset + 1] = green.coerceIn(0f, 1f)
        rgbScratch[targetOffset + 2] = blue.coerceIn(0f, 1f)
    }

    private fun buildGainMap(original: FloatArray, enhanced: FloatArray) {
        val pixels = outputGain.size
        for (index in 0 until pixels) {
            val redIndex = index
            val greenIndex = pixels + index
            val blueIndex = pixels * 2 + index
            val inputLuma = 0.2126f * original[redIndex] +
                0.7152f * original[greenIndex] +
                0.0722f * original[blueIndex]
            val outputLuma = 0.2126f * enhanced[redIndex].coerceIn(0f, 1f) +
                0.7152f * enhanced[greenIndex].coerceIn(0f, 1f) +
                0.0722f * enhanced[blueIndex].coerceIn(0f, 1f)
            outputGain[index] = if (inputLuma > 0.012f) {
                (outputLuma / inputLuma).coerceIn(0.55f, 2.8f)
            } else {
                1f
            }
        }
    }

    private fun sampleGain(x: Float, y: Float): Float {
        val width = CpgaNetEngine.INPUT_WIDTH
        val height = CpgaNetEngine.INPUT_HEIGHT
        val x0 = floor(x).toInt().coerceIn(0, width - 1)
        val y0 = floor(y).toInt().coerceIn(0, height - 1)
        val x1 = min(width - 1, x0 + 1)
        val y1 = min(height - 1, y0 + 1)
        val fx = (x - floor(x)).coerceIn(0f, 1f)
        val fy = (y - floor(y)).coerceIn(0f, 1f)
        val top = outputGain[y0 * width + x0] * (1f - fx) +
            outputGain[y0 * width + x1] * fx
        val bottom = outputGain[y1 * width + x0] * (1f - fx) +
            outputGain[y1 * width + x1] * fx
        return top * (1f - fy) + bottom * fy
    }
}
