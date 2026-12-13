package com.local.ktv

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/**
 * 语音听写（百度在线 REST）。
 *
 * 设计要点：
 * - 对外接口与旧版（Vosk 离线）保持一致，MainActivity 无需感知引擎切换；
 * - 不再引用任何 org.vosk.* / 原生库，Android 4.4（API 19）可用；
 * - 采集麦克风 PCM，用简单 VAD（端点检测）攒出一句完整语音后再提交百度识别，
 *   避免逐帧上传导致流量与请求数暴增；
 * - 密钥来自 [BaiduAsrConfig] 加密存储，未配置时 [prepare] 返回 false，安全降级。
 */
class OfflineVoice(context: Context) {
    fun interface Callback {
        fun onText(text: String)
    }

    private val context = context.applicationContext
    private var credential: BaiduAsrConfig.Credentials? = null
    @Volatile private var listenRunning = false
    private var listenThread: Thread? = null
    @Volatile private var phraseCount = 0

    fun isReady(): Boolean = credential != null

    /** 有可用密钥即可用（不再有 SDK<21 限制）；密钥有效性由配置页保存时校验。 */
    fun prepare(): Boolean {
        credential = BaiduAsrConfig.load(context)
        return credential != null
    }

    /** 保留接口：在线 REST 无法下发动态语法，仅记录热词数量供日志参考。 */
    @Synchronized fun setPhrases(phrases: JSONArray?) {
        phraseCount = phrases?.length() ?: 0
    }

    @Synchronized fun startListen(cb: Callback?) {
        if (credential == null || listenRunning) return
        val cred = credential ?: return
        listenRunning = true
        listenThread = Thread({
            var recorder: AudioRecord? = null
            try {
                recorder = openRecorder()
                loop(recorder, cred, cb)
            } catch (t: Throwable) {
                Log.w(TAG, "语音监听结束: $t")
            } finally {
                recorder?.runCatching { stop() }
                recorder?.runCatching { release() }
            }
        }, "ktv-asr-listen")
        listenThread?.start()
    }

    @Synchronized fun stopListen() {
        listenRunning = false
        val t = listenThread
        listenThread = null
        t?.runCatching { join(800) }
    }

    private fun loop(recorder: AudioRecord, cred: BaiduAsrConfig.Credentials, cb: Callback?) {
        val frame = ByteArray(FRAME_BYTES)
        recorder.startRecording()

        // 自适应噪声底噪：先采几帧静音估计环境音量
        var noise = 0f
        var warmup = 0
        while (listenRunning && warmup < 6) {
            val n = recorder.read(frame, 0, frame.size)
            if (n > 0) { noise += rms(frame, n); warmup++ }
        }
        if (warmup > 0) noise /= warmup
        val threshold = kotlin.math.max(noise * 2.2f, 260f)

        val pcm = ByteArrayOutputStream()
        var speaking = false
        var silentFrames = 0
        var speechFrames = 0

        while (listenRunning) {
            val n = recorder.read(frame, 0, frame.size)
            if (n <= 0) continue
            val level = rms(frame, n)
            val voiced = level >= threshold

            if (voiced) {
                if (!speaking) {
                    // 起始若干帧可能因突发噪声，累积到一定长度才确认为语音
                    pcm.reset()
                    speaking = true
                    speechFrames = 0
                }
                silentFrames = 0
                speechFrames++
                pcm.write(frame, 0, n)
            } else if (speaking) {
                silentFrames++
                pcm.write(frame, 0, n)
            }

            val durationMs = speechFrames * FRAME_MS
            val shouldEnd = speaking && (silentFrames >= END_SILENCE_FRAMES || durationMs >= MAX_UTTERANCE_MS)
            if (shouldEnd) {
                speaking = false
                val clip = pcm.toByteArray()
                pcm.reset()
                silentFrames = 0
                speechFrames = 0
                // 过滤过短片段（误触发）与过长片段（百度限制）
                if (durationMs >= MIN_UTTERANCE_MS && clip.size <= MAX_PCM_BYTES) {
                    val text = runCatching { BaiduAsrClient.recognize(clip, cred) }
                        .onFailure { Log.w(TAG, "识别请求失败: $it") }
                        .getOrNull()
                    if (!text.isNullOrEmpty()) cb?.onText(text)
                }
            }
        }
    }

    /** 均方根振幅，作为端点检测的能量指标。 */
    private fun rms(buf: ByteArray, len: Int): Float {
        if (len < 2) return 0f
        var sum = 0.0
        var i = 0
        while (i + 1 < len) {
            val s = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)
            val v = if (s > 32767) s - 65536 else s
            sum += v.toDouble() * v
            i += 2
        }
        return sqrt(sum / (len / 2)).toFloat()
    }

    private fun openRecorder(): AudioRecord {
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recBuf = maxOf(min, FRAME_BYTES * 4)
        val sources = if (Build.VERSION.SDK_INT >= 11) intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT,
        ) else intArrayOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT)
        for (source in sources) {
            val rec = AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, recBuf)
            if (rec.state == AudioRecord.STATE_INITIALIZED) return rec
            rec.runCatching { release() }
        }
        throw IllegalStateException("麦克风初始化失败")
    }

    fun close() {
        stopListen()
        credential = null
    }

    companion object {
        private const val TAG = "KtvVoice"
        const val SAMPLE_RATE = 16000
        private const val FRAME_MS = 50L
        private const val FRAME_BYTES = (SAMPLE_RATE / 1000 * FRAME_MS * 2).toInt() // 50ms * 16k * 2B = 1600
        private const val END_SILENCE_FRAMES = 8 // 静音 400ms 判为一句结束
        private const val MIN_UTTERANCE_MS = 500L
        private const val MAX_UTTERANCE_MS = 8000L
        private const val MAX_PCM_BYTES = 10 * 1024 * 1024 // 百度短语音上限 10MB
    }
}
