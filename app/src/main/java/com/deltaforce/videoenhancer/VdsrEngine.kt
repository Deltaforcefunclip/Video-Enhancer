package com.deltaforce.videoenhancer
import android.content.Context
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import java.io.Closeable

/** VDSR FP16 LiteRT GPU model: NHWC [1,256,256,1], normalized luminance. */
class VdsrEngine private constructor(
    private val model: CompiledModel,
    private val inputs: List<TensorBuffer>,
    private val outputs: List<TensorBuffer>
) : Closeable {
    @Volatile private var closed = false
    @Synchronized fun enhance(luma: FloatArray): FloatArray {
        check(!closed) { "Model sudah ditutup" }
        require(luma.size == INPUT_COUNT)
        inputs[0].writeFloat(luma)
        model.run(inputs, outputs)
        val result = outputs[0].readFloat()
        check(result.size == INPUT_COUNT && result.all { it.isFinite() }) {
            "Output VDSR tidak valid"
        }
        return result
    }
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        inputs.forEach { it.close() }
        outputs.forEach { it.close() }
        model.close()
    }
    companion object {
        const val INPUT_WIDTH = 256
        const val INPUT_HEIGHT = 256
        const val INPUT_COUNT = INPUT_WIDTH * INPUT_HEIGHT
        const val MODEL_ASSET = "vdsr_256_fp16.tflite"
        fun create(context: Context): VdsrEngine {
            val compiled = CompiledModel.create(
                context.assets, MODEL_ASSET, CompiledModel.Options(Accelerator.GPU), null
            )
            try {
                val input = compiled.createInputBuffers()
                val output = compiled.createOutputBuffers()
                require(input.isNotEmpty() && output.isNotEmpty()) { "Tensor VDSR tidak ditemukan" }
                return VdsrEngine(compiled, input, output)
            } catch (error: Exception) {
                compiled.close()
                throw error
            }
        }
    }
}
