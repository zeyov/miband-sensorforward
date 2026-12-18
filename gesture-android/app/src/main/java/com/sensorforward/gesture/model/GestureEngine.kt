package com.sensorforward.gesture.model

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.BuiltinNpuAcceleratorProvider
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import com.sensorforward.gesture.AppPrefs
import java.io.File
import kotlin.math.exp
import kotlin.math.max

/**
 * LiteRT gesture classifier:
 *  1. Try Qualcomm NPU (QNN with HTP performance mode) on Snapdragon devices.
 *  2. If the device/NPU libraries/model are unsupported or fail to compile,
 *     transparently fall back to LiteRT CPU inference.
 *
 * The bundled model is loaded from assets; a user-imported .tflite file is
 * loaded from app-private storage. Classes/colors always come from the app's
 * bundled metadata so custom weights keep the same output layout.
 */
class GestureEngine(private val context: Context) : AutoCloseable {
    data class Classification(val probabilities: FloatArray, val inferenceMs: Float)
    data class LoadOutcome(val backend: String, val source: String, val compileMs: Long, val fallbackReason: String?)

    private class Session(
        val model: CompiledModel,
        val env: Environment?,
        val inputs: List<TensorBuffer>,
        val outputs: List<TensorBuffer>,
    ) : AutoCloseable {
        override fun close() {
            inputs.forEach { runCatching { it.close() } }
            outputs.forEach { runCatching { it.close() } }
            runCatching { model.close() }
            env?.let { runCatching { it.close() } }
        }
    }

    private var session: Session? = null
    private var closed = false

    var config: GestureModelConfig? = null
        private set
    var backend: String = "—"
        private set
    var source: String = AppPrefs.SOURCE_BUNDLED
        private set
    var inputSize: Int = 0
        private set

    /** Load bundled or custom model; tries Qualcomm NPU first, then CPU. */
    @Synchronized
    fun load(useCustom: Boolean): LoadOutcome {
        if (closed) throw IllegalStateException("engine closed")
        closeSession()
        val bundled = GestureModelConfig.loadBundled(context)
        val customFile = AppPrefs.customModelFile(context)
        val wantCustom = useCustom && customFile.exists()
        val effectiveConfig = bundled.copy(isCustom = wantCustom, modelFile = customFile.name.takeIf { wantCustom } ?: bundled.modelFile)
        val expectedInput = bundled.windowFrames * 5
        if (bundled.windowFrames <= 0 || bundled.classes.isEmpty()) {
            throw IllegalArgumentException("模型配置缺少类别或窗口参数")
        }
        val start = SystemClock.elapsedRealtime()
        var npuError: String? = null

        // 1) Qualcomm NPU (JIT through LiteRT NPU runtime + QNN HTP libraries).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                android.util.Log.i("GestureEngine", "Trying Qualcomm NPU backend")
                val s = createNpuSession(wantCustom, customFile, expectedInput, bundled.classes.size)
                session = s
                config = effectiveConfig
                source = if (wantCustom) AppPrefs.SOURCE_CUSTOM else AppPrefs.SOURCE_BUNDLED
                backend = "高通 NPU"
                inputSize = expectedInput
                return LoadOutcome(backend, source, SystemClock.elapsedRealtime() - start, null)
            } catch (t: Throwable) {
                npuError = "${t.javaClass.simpleName}: ${t.message ?: "NPU 不可用"}"
                android.util.Log.w("GestureEngine", "NPU unavailable: $npuError", t)
            }
        } else {
            npuError = "需要 Android 8.0+ 才支持 NPU"
        }

        // 2) CPU fallback (always available).
        try {
            android.util.Log.i("GestureEngine", "Using LiteRT CPU backend")
            val s = createCpuSession(wantCustom, customFile, expectedInput, bundled.classes.size)
            session = s
            config = effectiveConfig
            source = if (wantCustom) AppPrefs.SOURCE_CUSTOM else AppPrefs.SOURCE_BUNDLED
            backend = "CPU"
            inputSize = expectedInput
            return LoadOutcome(backend, source, SystemClock.elapsedRealtime() - start, npuError)
        } catch (t: Throwable) {
            val detail = if (wantCustom) "自定义模型无法加载：${t.message}" else "内置模型无法加载：${t.message}"
            val err = if (wantCustom) "$detail；NPU 尝试：$npuError" else "$detail；NPU 尝试：$npuError"
            throw IllegalStateException(err, t)
        }
    }

    private fun preloadQualcommLibraries() {
        runCatching { System.loadLibrary("QnnSystem") }
        runCatching { System.loadLibrary("QnnHtp") }
    }

    private fun createNpuSession(useCustom: Boolean, customFile: File, expectedInput: Int, classCount: Int): Session {
        preloadQualcommLibraries()
        val env = Environment.create(BuiltinNpuAcceleratorProvider(context))
        var model: CompiledModel? = null
        var inputs: List<TensorBuffer>? = null
        var outputs: List<TensorBuffer>? = null
        try {
            val options = CompiledModel.Options(setOf(Accelerator.NPU)).apply {
                // Never silently fall back to CPU inside LiteRT: if Qualcomm NPU
                // cannot fully run the graph, throw and let load() use CPU explicitly.
                disableAutoFallbackToCpu()
                qualcommOptions = CompiledModel.QualcommOptions(
                    htpPerformanceMode = CompiledModel.QualcommOptions.HtpPerformanceMode.HIGH_PERFORMANCE
                )
            }
            model = if (useCustom) {
                CompiledModel.create(customFile.absolutePath, options, env)
            } else {
                CompiledModel.create(context.assets, GestureModelConfig.ASSET_MODEL, options, env)
            }
            inputs = model.createInputBuffers()
            outputs = model.createOutputBuffers()
            validateAndWarmup(model, inputs, outputs, expectedInput, classCount)
            val accelerated = try { model.isNonCpuFullyAccelerated() } catch (_: Throwable) { false }
            if (!accelerated) throw IllegalStateException("NPU 图未完全加速")
            return Session(model, env, inputs, outputs)
        } catch (t: Throwable) {
            inputs?.forEach { runCatching { it.close() } }
            outputs?.forEach { runCatching { it.close() } }
            runCatching { model?.close() }
            runCatching { env.close() }
            throw t
        }
    }

    private fun createCpuSession(useCustom: Boolean, customFile: File, expectedInput: Int, classCount: Int): Session {
        var model: CompiledModel? = null
        var inputs: List<TensorBuffer>? = null
        var outputs: List<TensorBuffer>? = null
        try {
            val options = CompiledModel.Options(setOf(Accelerator.CPU))
            model = if (useCustom) {
                CompiledModel.create(customFile.absolutePath, options)
            } else {
                CompiledModel.create(context.assets, GestureModelConfig.ASSET_MODEL, options)
            }
            inputs = model.createInputBuffers()
            outputs = model.createOutputBuffers()
            validateAndWarmup(model, inputs, outputs, expectedInput, classCount)
            return Session(model, null, inputs, outputs)
        } catch (t: Throwable) {
            inputs?.forEach { runCatching { it.close() } }
            outputs?.forEach { runCatching { it.close() } }
            runCatching { model?.close() }
            throw t
        }
    }

    private fun validateAndWarmup(model: CompiledModel, inputs: List<TensorBuffer>, outputs: List<TensorBuffer>, expectedInput: Int, classCount: Int) {
        if (inputs.size != 1 || outputs.size != 1) {
            throw IllegalArgumentException("模型输入/输出数量不符合要求（in=${inputs.size}, out=${outputs.size}）")
        }
        inputs[0].writeFloat(FloatArray(expectedInput))
        model.run(inputs, outputs)
        val logits = outputs[0].readFloat()
        if (logits.size != classCount) {
            throw IllegalArgumentException("模型输出为 ${logits.size} 类，当前需要 $classCount 类")
        }
        if (logits.any { !it.isFinite() }) throw IllegalArgumentException("模型输出包含无效数值")
    }

    @Synchronized
    fun classify(window: FloatArray): Classification {
        val s = session ?: throw IllegalStateException("模型未加载")
        if (window.size != inputSize) throw IllegalArgumentException("输入窗口长度应为 $inputSize，实际 ${window.size}")
        val started = SystemClock.elapsedRealtimeNanos()
        s.inputs[0].writeFloat(window)
        s.model.run(s.inputs, s.outputs)
        val logits = s.outputs[0].readFloat()
        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000f
        return Classification(softmax(logits), elapsedMs)
    }

    private fun softmax(logits: FloatArray): FloatArray {
        if (logits.isEmpty()) return FloatArray(0)
        val maxLogit = logits.maxOrNull() ?: 0f
        var sum = 0.0
        val probs = FloatArray(logits.size)
        for (i in logits.indices) {
            val e = exp((logits[i] - maxLogit).toDouble())
            probs[i] = e.toFloat()
            sum += e
        }
        if (sum <= 0.0) return FloatArray(logits.size) { 1f / logits.size }
        for (i in probs.indices) probs[i] = (probs[i] / sum).toFloat()
        return probs
    }

    private fun closeSession() {
        session?.let { runCatching { it.close() } }
        session = null
        inputSize = 0
    }

    @Synchronized
    override fun close() {
        closed = true
        closeSession()
    }

    companion object {
        /** Validate a user-selected .tflite file on CPU before accepting it. Returns null when valid. */
        fun validateCustomFile(context: Context, file: File): String? {
            val config = try { GestureModelConfig.loadBundled(context) } catch (t: Throwable) { return "无法读取内置模型配置" }
            var model: CompiledModel? = null
            var inputs: List<TensorBuffer>? = null
            var outputs: List<TensorBuffer>? = null
            return try {
                val options = CompiledModel.Options(setOf(Accelerator.CPU))
                model = CompiledModel.create(file.absolutePath, options)
                inputs = model.createInputBuffers()
                outputs = model.createOutputBuffers()
                if (inputs.size != 1 || outputs.size != 1) throw IllegalArgumentException("模型输入/输出数量不符合要求")
                inputs[0].writeFloat(FloatArray(config.windowFrames * 5))
                model.run(inputs, outputs)
                val logits = outputs[0].readFloat()
                if (logits.size != config.classes.size) {
                    throw IllegalArgumentException("模型输出为 ${logits.size} 类，当前应用需要 ${config.classes.size} 类")
                }
                if (logits.any { !it.isFinite() }) throw IllegalArgumentException("模型输出包含无效数值")
                null
            } catch (t: Throwable) {
                "无效模型：${t.javaClass.simpleName}: ${t.message ?: ""}"
            } finally {
                inputs?.forEach { runCatching { it.close() } }
                outputs?.forEach { runCatching { it.close() } }
                runCatching { model?.close() }
            }
        }
    }
}
