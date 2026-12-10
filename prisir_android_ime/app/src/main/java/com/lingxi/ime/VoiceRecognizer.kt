package com.lingxi.ime

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.getOfflineModelConfig
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 灵犀安卓端语音转文字（2026-12-10）。
 *
 * 引擎：sherpa-onnx SenseVoice int8（zh/en/ja/ko/yue，2024-07-17），完全本地、离线。
 * 2025-09-09 版官方明确不支持标点；2024-07-17 版配合 ITN 可自动加「，。」。
 * 模型与 so 来自官方 2.0.3 预编译 APK（已在华为平板 M6 真机验证可加载）。
 *
 * 设计要点：
 *   · 懒加载：首次录音后才在后台线程初始化识别器（模型 237MB，加载数秒，不阻塞 IME 启动）
 *   · 单例：识别器常驻，避免每次按键重新加载模型
 *   · 录音：16kHz / 单声道 / PCM16，最长 [MAX_MS]，到时自动停
 *   · 回调统一在主线程，方便 IME 直接 commitText
 */
class VoiceRecognizer private constructor(private val appCtx: Context) {

    companion object {
        private const val TAG = "LingxiVoice"
        const val SAMPLE_RATE = 16000
        // SenseVoice 擅长短句；单段上限 20s，超时自动停止并识别
        const val MAX_MS = 20_000

        @Volatile
        private var INSTANCE: VoiceRecognizer? = null

        fun get(context: Context): VoiceRecognizer =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: VoiceRecognizer(context.applicationContext).also { INSTANCE = it }
            }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 识别器（懒加载，后台线程构造）。 */
    @Volatile
    private var recognizer: OfflineRecognizer? = null
    private var initFailed: String? = null

    /** 正在加载模型。 */
    val isLoading = AtomicBoolean(false)

    /** 正在录音。 */
    val isRecording = AtomicBoolean(false)

    /** 加载状态供 UI 显示。 */
    enum class State { IDLE, LOADING, READY, RECORDING, RECOGNIZING, ERROR }

    @Volatile
    var state: State = State.IDLE
        private set

    private var recorder: AudioRecord? = null
    private var recordThread: Thread? = null
    private val samples = java.io.ByteArrayOutputStream()

    /** 录音开始时间戳，用于超时判断。 */
    private var startAtMs = 0L

    /** 是否正在识别（防止重复触发）。 */
    private val busy = AtomicBoolean(false)

    /**
     * 用户已经松开空格，但模型还在加载、录音尚未真正开始。
     *
     * 首次使用要加载 237MB 模型（数秒）。若用户在这期间松手，旧逻辑会等模型加载完
     * 再自顾自录音 20 秒 —— 键盘一直卡在红色语音界面，用户以为语音输入坏了。
     */
    @Volatile
    private var stopRequested = false

    /** 识别结果回调（主线程）。text 为空表示无内容/失败，err 给出原因。 */
    fun interface Callback {
        fun onResult(text: String, err: String?)
    }

    /** 状态变化回调（主线程），用于键盘上显示"加载中/聆听中/识别中"。 */
    fun interface StateListener {
        fun onState(state: State)
    }

    @Volatile
    var stateListener: StateListener? = null
        private set

    fun setStateListener(l: StateListener?) {
        stateListener = l
    }

    private fun setState(s: State) {
        state = s
        mainHandler.post { stateListener?.onState(s) }
    }

    /**
     * 确保识别器就绪。若尚未初始化，后台线程加载模型，完成后回调。
     * 线程安全：并发调用只会触发一次加载。
     */
    fun ensureReady(onReady: (ok: Boolean, err: String?) -> Unit) {
        if (recognizer != null) {
            onReady(true, null)
            return
        }
        initFailed?.let {
            onReady(false, it)
            return
        }
        if (!isLoading.compareAndSet(false, true)) {
            // 正在加载：轮询等待（间隔 100ms），最多 30s
            waitReady(onReady)
            return
        }
        setState(State.LOADING)
        Thread {
            try {
                val cfg = OfflineRecognizerConfig(
                    modelConfig = getOfflineModelConfig(15)!!, // SenseVoice int8 2024-07-17（支持 ITN 标点）
                )
                // 关键：开启逆文本归一化，模型才会输出 ，。？！ 等标点
                cfg.modelConfig.senseVoice.useInverseTextNormalization = true
                if (cfg.modelConfig.numThreads == 1) cfg.modelConfig.numThreads = 2
                val rec = OfflineRecognizer(assetManager = appCtx.assets, config = cfg)
                recognizer = rec
                Log.i(TAG, "recognizer initialized (SenseVoice int8 2024-07-17, ITN on)")
                setState(State.READY)
                mainHandler.post { onReady(true, null) }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                initFailed = msg
                Log.e(TAG, "init failed: $msg")
                setState(State.ERROR)
                mainHandler.post { onReady(false, msg) }
            } finally {
                isLoading.set(false)
            }
        }.apply { name = "lingxi-asr-init"; isDaemon = true }.start()
    }

    private fun waitReady(onReady: (ok: Boolean, err: String?) -> Unit) {
        Thread {
            val deadline = System.currentTimeMillis() + 30_000
            while (isLoading.get() && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(100) } catch (_: InterruptedException) { break }
            }
            val rec = recognizer
            val err = initFailed
            mainHandler.post {
                if (rec != null) onReady(true, null)
                else onReady(false, err ?: "模型加载超时")
            }
        }.apply { name = "lingxi-asr-wait"; isDaemon = true }.start()
    }

    /** 开始录音。返回 false 表示忙（正在录音/识别/加载失败）。 */
    fun start(cb: Callback): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        stopRequested = false
        ensureReady { ok, err ->
            if (!ok) {
                busy.set(false)
                setState(State.ERROR)
                cb.onResult("", "语音引擎加载失败：$err")
                return@ensureReady
            }
            if (stopRequested) {
                // 松手时模型还没加载完 → 别再偷偷开始录音
                busy.set(false)
                setState(State.IDLE)
                cb.onResult("", "语音已取消")
                return@ensureReady
            }
            doStartRecord(cb)
        }
        return true
    }

    private fun doStartRecord(cb: Callback) {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            busy.set(false)
            setState(State.ERROR)
            cb.onResult("", "录音设备不可用")
            return
        }
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2,
            )
        } catch (t: Throwable) {
            busy.set(false)
            setState(State.ERROR)
            cb.onResult("", "录音启动失败：${t.message ?: t.javaClass.simpleName}")
            return
        }
        try {
            rec.startRecording()
        } catch (t: Throwable) {
            try { rec.release() } catch (_: Throwable) {}
            busy.set(false)
            setState(State.ERROR)
            cb.onResult("", "录音启动失败：${t.message ?: t.javaClass.simpleName}")
            return
        }
        recorder = rec
        samples.reset()
        startAtMs = System.currentTimeMillis()
        isRecording.set(true)
        setState(State.RECORDING)

        val buf = ByteArray(minBuf)
        recordThread = Thread {
            try {
                while (isRecording.get()) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) samples.write(buf, 0, n)
                    if (System.currentTimeMillis() - startAtMs >= MAX_MS) break
                }
            } catch (t: Throwable) {
                Log.w(TAG, "record loop: ${t.message}")
            }
            // 录音结束 → 识别
            mainHandler.post { doRecognize(cb) }
        }.apply { name = "lingxi-asr-record"; isDaemon = true }
        recordThread?.start()
    }

    /** 停止录音；若已停止则触发识别。 */
    fun stop() {
        stopRequested = true
        if (!isRecording.compareAndSet(true, false)) return
        try { recorder?.stop() } catch (_: Throwable) {}
        mainHandler.post { setState(State.RECOGNIZING) }
    }

    /** 取消本次录音（丢弃，不识别）。 */
    fun cancel() {
        stopRequested = true
        isRecording.set(false)
        try { recorder?.stop() } catch (_: Throwable) {}
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null
        busy.set(false)
        setState(State.IDLE)
    }

    private fun doRecognize(cb: Callback) {
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null
        val r = recognizer
        if (r == null) {
            busy.set(false)
            setState(State.ERROR)
            cb.onResult("", "语音引擎未就绪")
            return
        }
        setState(State.RECOGNIZING)
        // 识别放后台线程（237MB 模型推理可能数百 ms ~ 数秒）
        Thread {
            var text = ""
            var err: String? = null
            try {
                val pcm = samples.toByteArray()
                if (pcm.size < SAMPLE_RATE) { // 不足 0.5 秒
                    err = "录音太短"
                } else {
                    // PCM16 byte[] → float[] [-1,1]
                    val floatSamples = FloatArray(pcm.size / 2)
                    for (i in floatSamples.indices) {
                        val lo = pcm[i * 2].toInt() and 0xff
                        val hi = pcm[i * 2 + 1].toInt() and 0xff
                        var v = (lo or (hi shl 8))
                        if (v >= 0x8000) v -= 0x10000
                        floatSamples[i] = v / 32768f
                    }
                    val stream = r.createStream()
                    try {
                        stream.acceptWaveform(floatSamples, SAMPLE_RATE)
                        r.decode(stream)
                        text = r.getResult(stream).text.trim()
                    } finally {
                        stream.release()
                    }
                }
            } catch (t: Throwable) {
                err = t.message ?: t.javaClass.simpleName
                Log.e(TAG, "recognize failed: $err")
            } finally {
                busy.set(false)
                setState(State.IDLE)
            }
            mainHandler.post { cb.onResult(text, err) }
        }.apply { name = "lingxi-asr-infer"; isDaemon = true }.start()
    }

    /** 释放引擎（进程退出时可调用；一般常驻不释放）。 */
    fun release() {
        isRecording.set(false)
        try { recorder?.stop() } catch (_: Throwable) {}
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null
        try { recognizer?.release() } catch (_: Throwable) {}
        recognizer = null
    }
}
