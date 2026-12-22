package com.touchlink.android.wechat

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

internal class PpOcrV4LineVerifier private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String,
    private val dictionary: List<String>,
    private val ownsSession: Boolean = true,
) : LocalScreenOcrCapture.SecondaryLineVerifier {

    private val cancelLock = Any()
    private val aborted = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private var activeRunOptions: OrtSession.RunOptions? = null

    override fun cancel() {
        synchronized(cancelLock) {
            aborted.set(true)
            activeRunOptions?.let { opts ->
                runCatching { opts.setTerminate(true) }
            }
        }
    }

    override fun recognizeLine(
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        boundsNorm: IntArray,
    ): LocalScreenOcrCapture.SecondaryLineResult? = recognizeWithExpandRatio(
        widthPx = widthPx,
        heightPx = heightPx,
        pixelReader = pixelReader,
        boundsNorm = boundsNorm,
        expandRatio = PpOcrV4Codec.DEFAULT_CROP_EXPAND_RATIO,
    )

    override fun recognizeLineExact(
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        boundsNorm: IntArray,
    ): LocalScreenOcrCapture.SecondaryLineResult? = recognizeWithExpandRatio(
        widthPx = widthPx,
        heightPx = heightPx,
        pixelReader = pixelReader,
        boundsNorm = boundsNorm,
        expandRatio = 0.0f,
    )

    private fun recognizeWithExpandRatio(
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        boundsNorm: IntArray,
        expandRatio: Float,
    ): LocalScreenOcrCapture.SecondaryLineResult? {
        if (aborted.get() || closed.get()) return null
        val cropRect = PpOcrV4Codec.computeExpandedCropRect(
            boundsNorm = boundsNorm,
            widthPx = widthPx,
            heightPx = heightPx,
            expandRatio = expandRatio,
        ) ?: return null
        val (paddedW, tensorData) = PpOcrV4Codec.sampleAndEncodeBgrNchw(
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
            cropRect = cropRect,
            shouldAbort = { aborted.get() || closed.get() },
        ) ?: return null
        if (aborted.get() || closed.get()) return null

        val shape = longArrayOf(1L, 3L, PpOcrV4Codec.INPUT_HEIGHT.toLong(), paddedW.toLong())
        val inputTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(tensorData), shape)
        val runOptions = OrtSession.RunOptions()
        return try {
            inputTensor.use { tensor ->
                val runAllowed = synchronized(cancelLock) {
                    if (aborted.get() || closed.get()) {
                        false
                    } else {
                        activeRunOptions = runOptions
                        true
                    }
                }
                if (!runAllowed) return null
                session.run(mapOf(inputName to tensor), runOptions).use { results ->
                    if (aborted.get() || closed.get()) return null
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
        } finally {
            synchronized(cancelLock) {
                activeRunOptions = null
            }
            runCatching { runOptions.close() }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            cancel()
            if (ownsSession) {
                runCatching { session.close() }
            }
        }
    }

    companion object {
        private data class CompiledModel(
            val env: OrtEnvironment,
            val session: OrtSession,
            val inputName: String,
            val dictionary: List<String>,
        )

        private val modelLoadLock = Any()
        @Volatile
        private var cachedModel: CompiledModel? = null

        private fun loadCompiledModel(context: Context): CompiledModel? {
            return runCatching {
                val appContext = context.applicationContext ?: context
                val modelBytes = appContext.assets.open(PpOcrV4Codec.ASSET_MODEL_PATH).use { it.readBytes() }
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
                // Warm up ONNX execution providers & arena memory once during cold-init budget
                // so the first real verification/baseline frame does not spend inference timeout on JIT setup.
                runCatching {
                    val warmShape = longArrayOf(
                        1L,
                        3L,
                        PpOcrV4Codec.INPUT_HEIGHT.toLong(),
                        PpOcrV4Codec.MIN_PADDED_WIDTH.toLong(),
                    )
                    val warmBuf = FloatBuffer.allocate(
                        3 * PpOcrV4Codec.INPUT_HEIGHT * PpOcrV4Codec.MIN_PADDED_WIDTH,
                    )
                    OnnxTensor.createTensor(env, warmBuf, warmShape).use { warmTensor ->
                        OrtSession.RunOptions().use { warmOpts ->
                            session.run(mapOf(inputName to warmTensor), warmOpts).close()
                        }
                    }
                }
                CompiledModel(
                    env = env,
                    session = session,
                    inputName = inputName,
                    dictionary = dict,
                )
            }.getOrNull()
        }

        @JvmStatic
        fun open(context: Context): LocalScreenOcrCapture.SecondaryLineVerifier? {
            val loaded = cachedModel ?: synchronized(modelLoadLock) {
                cachedModel ?: loadCompiledModel(context)?.also { cachedModel = it }
            } ?: return null
            return PpOcrV4LineVerifier(
                env = loaded.env,
                session = loaded.session,
                inputName = loaded.inputName,
                dictionary = loaded.dictionary,
                ownsSession = false,
            )
        }
    }
}
