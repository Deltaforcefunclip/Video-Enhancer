package com.deltaforce.videoenhancer

import android.content.Context
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import java.io.Closeable

/**
 * CPGA-Net low-light enhancement model.
 *
 * Model tensor contract:
 * Input/output: [1, 3, 256, 256], NCHW, RGB float values in [0, 1].
 * The current model is GPU-only in this FP16 build. It is not silently
 * replaced by a CPU approximation if GPU compilation fails.
 */
class CpgaNetEngine private constructor(
    private val compiledModel: CompiledModel,
    private val inputBuffers: List<TensorBuffer>,
    private val outputBuffers: List<TensorBuffer>
) : Closeable {

    @Synchronized
    fun enhance(rgbNchw: FloatArray): FloatArray {
        check(!closed) { "Model sudah ditutup" }
        require(rgbNchw.size == INPUT_FLOAT_COUNT) {
            "Ukuran input harus $INPUT_FLOAT_COUNT nilai RGB NCHW"
        }
        require(rgbNchw.all { it.isFinite() }) {
            "Input berisi nilai non-finite"
        }

        inputBuffers[0].writeFloat(rgbNchw)
        compiledModel.run(inputBuffers, outputBuffers)
        val result = outputBuffers[0].readFloat()
        check(result.size == INPUT_FLOAT_COUNT) {
            "Ukuran output model tidak sesuai"
        }
        return result
    }

    @Volatile
    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        inputBuffers.forEach { it.close() }
        outputBuffers.forEach { it.close() }
        compiledModel.close()
    }

    companion object {
        const val INPUT_WIDTH = 256
        const val INPUT_HEIGHT = 256
        const val INPUT_FLOAT_COUNT = 3 * INPUT_WIDTH * INPUT_HEIGHT
        const val MODEL_ASSET = "cpga_fp16.tflite"

        fun create(context: Context): CpgaNetEngine {
            val model = CompiledModel.create(
                context.assets,
                MODEL_ASSET,
                CompiledModel.Options(Accelerator.GPU),
                null
            )

            try {
                val inputs = model.createInputBuffers()
                val outputs = model.createOutputBuffers()
                require(inputs.isNotEmpty() && outputs.isNotEmpty()) {
                    "Tensor input/output model tidak ditemukan"
                }
                return CpgaNetEngine(model, inputs, outputs)
            } catch (error: Exception) {
                model.close()
                throw error
            }
        }
    }
}
