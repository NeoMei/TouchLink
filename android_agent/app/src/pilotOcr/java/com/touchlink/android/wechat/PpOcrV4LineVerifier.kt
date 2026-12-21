package com.touchlink.android.wechat

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.FloatBuffer

internal class PpOcrV4LineVerifier private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String,
    private val dictionary: List<String>,
) : LocalScreenOcrCapture.SecondaryLineVerifier {

    override suspend fun recognizeLine(
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        boundsNorm: IntArray,
    ): LocalScreenOcrCapture.SecondaryLineResult? {
        val cropRect = PpOcrV4Codec.computeExpandedCropRect(boundsNorm, widthPx, heightPx) ?: return null
        val (paddedW, tensorData) = PpOcrV4Codec.sampleAndEncodeBgrNchw(
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
            cropRect = cropRect,
        ) ?: return null
        val shape = longArrayOf(1L, 3L, PpOcrV4Codec.INPUT_HEIGHT.toLong(), paddedW.toLong())
        val inputTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(tensorData), shape)
        return inputTensor.use { tensor ->
            session.run(mapOf(inputName to tensor)).use { results ->
                val outVal = if (results.size() > 0) results.get(0) else null
                val outTensor = outVal as? OnnxTensor ?: return null
                val outShape = outTensor.info.shape
                if (outShape.size < 3) return null
                val steps = outShape[1].toInt()
                val vocab = outShape[2].toInt()
                if (steps <= 0 || vocab <= 0) return null
                val buf = outTensor.floatBuffer
                val rawLogits = FloatArray(buf.remaining())
                buf.get(rawLogits)
                PpOcrV4Codec.decodeCtcGreedy(rawLogits, steps, vocab, dictionary)
            }
        }
    }

    override fun close() {
        runCatching { session.close() }
    }

    companion object {
        @JvmStatic
        fun open(context: Context): LocalScreenOcrCapture.SecondaryLineVerifier? {
            return runCatching {
                val modelBytes = context.assets.open(PpOcrV4Codec.ASSET_MODEL_PATH).use { it.readBytes() }
                if (modelBytes.isEmpty()) return null
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions()
                val session = try {
                    opts.setIntraOpNumThreads(2)
                    env.createSession(modelBytes, opts)
                } finally {
                    runCatching { opts.close() }
                }
                val charMeta = session.metadata.customMetadata["character"].orEmpty()
                val dict = PpOcrV4Codec.parseCharacterDictionary(charMeta)
                val inputName = session.inputNames.firstOrNull() ?: "x"
                if (dict.size <= 2) {
                    runCatching { session.close() }
                    return null
                }
                PpOcrV4LineVerifier(
                    env = env,
                    session = session,
                    inputName = inputName,
                    dictionary = dict,
                )
            }.getOrNull()
        }
    }
}
