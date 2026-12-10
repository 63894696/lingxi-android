package com.lingxi.ime

import android.content.Context
import android.util.Log
import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 离线手写识别引擎 —— ochwpro StrokeTransformer（MIT, ximeiorg/ochwpro）。
 *
 * 模型：assets/ochwpro/ochwpro-int8.onnx（2.2MB，输入 input(1,200,5)+mask(1,200)，输出 logits(1,7356)）
 * 字符表：assets/ochwpro/char_index.json（7356 类）
 * 完全本地推理，无网络、无付费 key。
 *
 * 特征与 ochwpro/dataset.py::strokes_to_sequence 严格一致：
 *   [x_norm, y_norm, dx_norm, dy_norm, pen_down]，每笔末点 pen_down=0；
 *   坐标按整字 bbox 归一化到 [0,1]，range 下限 1.0；
 *   点密度下采样到每笔 ≤8 点（匹配 CASIA 训练分布）；
 *   序列 pad/截断到固定 200，mask 为 bool。
 */
class HandwritingRecognizer(private val context: Context) {

    companion object {
        private const val TAG = "LingxiHW"
        private const val MODEL = "ochwpro/ochwpro-int8.onnx"
        private const val CHARS = "ochwpro/char_index.json"
        private const val SEQ_LEN = 200
        private const val MAX_POINTS_PER_STROKE = 8
        private const val TOP_K = 10
    }

    data class Candidate(val text: String, val score: Float)

    private val ready = AtomicBoolean(false)
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var chars: List<String> = emptyList()

    /** 首次使用才初始化（把 assets 拷到 filesDir 再交给 ORT 加载）。 */
    private fun ensureReady(): Boolean {
        if (ready.get()) return true
        synchronized(this) {
            if (ready.get()) return true
            try {
                val dir = File(context.filesDir, "ochwpro")
                if (!dir.exists()) dir.mkdirs()
                val modelFile = File(dir, "ochwpro-int8.onnx")
                if (!modelFile.exists() || modelFile.length() < 100_000L) {
                    context.assets.open(MODEL).use { input ->
                        modelFile.outputStream().use { out -> input.copyTo(out) }
                    }
                }
                val charJson = context.assets.open(CHARS).bufferedReader().use { it.readText() }
                val arr = JSONObject(charJson).getJSONArray("chars")
                val list = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) list.add(arr.getString(i))

                val e = OrtEnvironment.getEnvironment()
                val so = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                val s = e.createSession(modelFile.absolutePath, so)
                env = e
                session = s
                chars = list
                ready.set(true)
                Log.i(TAG, "handwriting engine ready: ${chars.size} classes, model=${modelFile.length()}B")
                return true
            } catch (t: Throwable) {
                Log.e(TAG, "handwriting init failed: ${t.javaClass.simpleName}: ${t.message}")
                return false
            }
        }
    }

    /** 是否已有可用引擎（用于 UI 状态提示）。 */
    fun isReady(): Boolean = ready.get()

    /** 服务侧预热（同步初始化，通常在识别回调里调用）。 */
    fun ensureReadyForService(): Boolean = ensureReady()

    /**
     * 识别一批笔画。坐标是画布 view 内像素。
     * 返回按分数降序的汉字候选（最多 [TOP_K]）。
     */
    fun recognizeBlocking(strokes: List<List<Pair<Float, Float>>>): List<Candidate> {
            if (strokes.isEmpty() || strokes.sumOf { it.size } < 2) return emptyList()
            if (!ensureReady()) return emptyList()
            val e = env ?: return emptyList()
            val s = session ?: return emptyList()
            return try {
                val seq = buildFeatures(strokes)
                val n = seq.size / 5
                // input (1, SEQ_LEN, 5)
                val input = FloatArray(SEQ_LEN * 5)
                System.arraycopy(seq, 0, input, 0, seq.size)
                val xTensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(input), longArrayOf(1, SEQ_LEN.toLong(), 5L))
                // mask (1, SEQ_LEN) bool：ORT Java 用 ByteBuffer + OnnxJavaType.BOOL
                val maskBytes = ByteArray(SEQ_LEN) { if (it < n) 1 else 0 }
                val mTensor = OnnxTensor.createTensor(
                    e, ByteBuffer.wrap(maskBytes), longArrayOf(1, SEQ_LEN.toLong()), OnnxJavaType.BOOL
                )
                val result = s.run(mapOf("input" to xTensor, "mask" to mTensor))
                @Suppress("UNCHECKED_CAST")
                val logits = (result[0].value as Array<FloatArray>)[0]
                xTensor.close()
                mTensor.close()
                result.close()

                // softmax + top-K（只保留 CJK 统一表意文字）
                val probs = FloatArray(logits.size)
                var max = Float.NEGATIVE_INFINITY
                for (v in logits) if (v > max) max = v
                var sum = 0f
                for (i in logits.indices) {
                    val p = Math.exp((logits[i] - max).toDouble()).toFloat()
                    probs[i] = p
                    sum += p
                }
                val idx = ArrayList<Int>(TOP_K * 4)
                for (i in probs.indices) if (isCjk(chars[i])) idx.add(i)
                idx.sortByDescending { probs[it] }
                val out = ArrayList<Candidate>(TOP_K)
                for (i in idx) {
                    if (out.size >= TOP_K) break
                    out.add(Candidate(chars[i], probs[i] / sum))
                }
                if (out.isEmpty()) {
                    // 极端兜底：字符表里若无汉字，取最高分
                    val all = probs.indices.sortedByDescending { probs[it] }.take(TOP_K)
                    for (i in all) out.add(Candidate(chars[i], probs[i] / sum))
                }
                Log.i(TAG, "recognize: strokes=${strokes.size} points=$n top=${out.take(3).joinToString { "${it.text}:${"%.2f".format(it.score)}" }}")
                out
            } catch (t: Throwable) {
                Log.e(TAG, "recognize failed: ${t.javaClass.simpleName}: ${t.message}")
                emptyList()
            }
        }

    /** strokes -> (T,5) 扁平特征，与 Python/Rust 参考实现一致。 */
    private fun buildFeatures(strokes: List<List<Pair<Float, Float>>>): FloatArray {
        // 1) 下采样：每笔均匀取 ≤8 点，保留首尾
        val simplified = strokes.map { stroke ->
            val n = stroke.size
            if (n <= MAX_POINTS_PER_STROKE) {
                stroke
            } else {
                val step = (n - 1).toFloat() / (MAX_POINTS_PER_STROKE - 1)
                val out = ArrayList<Pair<Float, Float>>(MAX_POINTS_PER_STROKE)
                for (i in 0 until MAX_POINTS_PER_STROKE) {
                    out.add(stroke[(i * step + 0.5f).toInt().coerceIn(0, n - 1)])
                }
                out[out.size - 1] = stroke[n - 1]
                out
            }
        }
        // 2) 展平 + pen_down（每笔末点 0）
        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        val pen = ArrayList<Float>()
        for (stroke in simplified) {
            for ((x, y) in stroke) {
                xs.add(x); ys.add(y); pen.add(1f)
            }
            if (pen.isNotEmpty()) pen[pen.size - 1] = 0f
        }
        if (xs.isEmpty()) return FloatArray(5)
        // 3) bbox 归一化
        var minX = Float.MAX_VALUE; var maxX = Float.MIN_VALUE
        var minY = Float.MAX_VALUE; var maxY = Float.MIN_VALUE
        for (i in xs.indices) {
            if (xs[i] < minX) minX = xs[i]
            if (xs[i] > maxX) maxX = xs[i]
            if (ys[i] < minY) minY = ys[i]
            if (ys[i] > maxY) maxY = ys[i]
        }
        val rangeX = Math.max(maxX - minX, 1f)
        val rangeY = Math.max(maxY - minY, 1f)
        val n = xs.size
        val feat = FloatArray(n * 5)
        var prevX = xs[0]; var prevY = ys[0]
        for (i in 0 until n) {
            val o = i * 5
            feat[o] = (xs[i] - minX) / rangeX
            feat[o + 1] = (ys[i] - minY) / rangeY
            feat[o + 2] = (xs[i] - prevX) / rangeX
            feat[o + 3] = (ys[i] - prevY) / rangeY
            feat[o + 4] = pen[i]
            prevX = xs[i]; prevY = ys[i]
        }
        return feat
    }

    private fun isCjk(ch: String): Boolean {
        if (ch.length != 1) return false
        val c = ch[0]
        return c in '\u4e00'..'\u9fff' || c in '\u3400'..'\u4dbf'
    }
}
