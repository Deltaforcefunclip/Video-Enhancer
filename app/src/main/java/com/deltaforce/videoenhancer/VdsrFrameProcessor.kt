package com.deltaforce.videoenhancer
import android.graphics.ImageFormat
import android.media.Image
import kotlin.math.floor
import kotlin.math.min

/**
 * Applies the VDSR luminance residual at source resolution. The 256x256 input
 * is letterboxed to preserve aspect ratio; original chroma is copied unchanged.
 */
class VdsrFrameProcessor(private val engine: VdsrEngine) {
    private val input = FloatArray(VdsrEngine.INPUT_COUNT)
    private var resultPlane = ByteArray(0)
    private var scale = 1f
    private var offsetX = 0f
    private var offsetY = 0f

    @Synchronized fun enhance(source: Image, destination: Image) {
        require(source.format == ImageFormat.YUV_420_888 && destination.format == ImageFormat.YUV_420_888)
        require(source.width == destination.width && source.height == destination.height)
        val width = source.width
        val height = source.height
        val yPlane = source.planes[0]
        val src = yPlane.buffer.duplicate()
        val base = src.position()
        scale = min(256f / width, 256f / height)
        offsetX = (256f - width * scale) * 0.5f
        offsetY = (256f - height * scale) * 0.5f

        for (my in 0 until 256) for (mx in 0 until 256) {
            val sx = ((mx - offsetX) / scale).coerceIn(0f, (width - 1).toFloat())
            val sy = ((my - offsetY) / scale).coerceIn(0f, (height - 1).toFloat())
            input[my * 256 + mx] = sampleSource(src, base, yPlane.rowStride, yPlane.pixelStride, sx, sy)
        }
        val refined = engine.enhance(input)
        if (resultPlane.size != width * height) resultPlane = ByteArray(width * height)

        for (y in 0 until height) {
            val row = base + y * yPlane.rowStride
            for (x in 0 until width) {
                val raw = (src.get(row + x * yPlane.pixelStride).toInt() and 255)
                val original = ((raw - 16f) / 219f).coerceIn(0f, 1f)
                val mx = (x * scale + offsetX).coerceIn(0f, 255f)
                val my = (y * scale + offsetY).coerceIn(0f, 255f)
                val before = sampleTensor(input, mx, my)
                val after = sampleTensor(refined, mx, my).coerceIn(0f, 1f)
                val residual = (after - before).coerceIn(-0.18f, 0.18f)
                resultPlane[y * width + x] =
                    (16f + (original + residual * 0.85f).coerceIn(0f, 1f) * 219f)
                        .toInt().coerceIn(16, 235).toByte()
            }
        }
        writeLuma(resultPlane, width, height, destination.planes[0])
        copyPlane(source.planes[1], destination.planes[1], (width + 1) / 2, (height + 1) / 2)
        copyPlane(source.planes[2], destination.planes[2], (width + 1) / 2, (height + 1) / 2)
    }

    private fun sampleSource(
        buffer: java.nio.ByteBuffer, base: Int, rowStride: Int, pixelStride: Int,
        x: Float, y: Float
    ): Float = bilinear(x, y) { px, py ->
        val raw = buffer.get(base + py * rowStride + px * pixelStride).toInt() and 255
        ((raw - 16f) / 219f).coerceIn(0f, 1f)
    }

    private fun sampleTensor(data: FloatArray, x: Float, y: Float): Float =
        bilinear(x, y) { px, py -> data[py * 256 + px] }

    private inline fun bilinear(x: Float, y: Float, read: (Int, Int) -> Float): Float {
        val x0 = floor(x).toInt().coerceIn(0, 255)
        val y0 = floor(y).toInt().coerceIn(0, 255)
        val x1 = min(255, x0 + 1)
        val y1 = min(255, y0 + 1)
        val fx = (x - x0).coerceIn(0f, 1f)
        val fy = (y - y0).coerceIn(0f, 1f)
        val top = read(x0, y0) * (1f - fx) + read(x1, y0) * fx
        val bottom = read(x0, y1) * (1f - fx) + read(x1, y1) * fx
        return top * (1f - fy) + bottom * fy
    }

    private fun writeLuma(data: ByteArray, width: Int, height: Int, plane: Image.Plane) {
        val dst = plane.buffer
        val base = dst.position()
        for (y in 0 until height) for (x in 0 until width) {
            dst.put(base + y * plane.rowStride + x * plane.pixelStride, data[y * width + x])
        }
    }

    private fun copyPlane(source: Image.Plane, destination: Image.Plane, width: Int, height: Int) {
        val src = source.buffer.duplicate()
        val dst = destination.buffer
        val sb = src.position()
        val db = dst.position()
        for (y in 0 until height) for (x in 0 until width) {
            val value = src.get(sb + y * source.rowStride + x * source.pixelStride)
            dst.put(db + y * destination.rowStride + x * destination.pixelStride, value)
        }
    }
}
