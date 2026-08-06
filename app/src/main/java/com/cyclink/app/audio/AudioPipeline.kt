package com.cyclink.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 音频管线 - 编排采集、降噪、VAD、编码、混音、播放的完整流程
 *
 * 音频链路:
 * 采集: Mic -> AudioRecord -> WebRTC NS -> VAD -> 回调给上层 (发送)
 * 播放: 上层传入 (接收) -> 混音器 -> AudioTrack -> 扬声器/LE Audio
 *
 * 参数: 16kHz 采样率, 单声道, 16-bit PCM, 40ms 帧长 (640 bytes/帧)
 */
class AudioPipeline(private val audioManager: AudioManager) {

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHANNEL_IN_MONO = AudioFormat.CHANNEL_IN_MONO   // 16, 用于 AudioRecord
        const val CHANNEL_OUT_MONO = AudioFormat.CHANNEL_OUT_MONO // 4,  用于 AudioTrack
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        const val FRAME_MS = 40
        const val FRAME_SIZE = (SAMPLE_RATE * 2 * FRAME_MS) / 1000 // 1280 bytes  (16-bit mono)
        const val BUFFER_SIZE = FRAME_SIZE * 4 // 4 帧缓冲
    }

    enum class State {
        IDLE, RUNNING, ERROR
    }

    private var scope = CoroutineScope(Dispatchers.IO)
    private val mixer = AudioMixer()
    private val processor = WebRtcAudioProcessor()
    private val isRunning = AtomicBoolean(false)

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    private val _state = MutableStateFlow(State.IDLE)
    val state: StateFlow<State> = _state.asStateFlow()

    /** 麦克风静音状态 */
    @Volatile var isMicMuted = false
    /** 扬声器静音状态 */
    @Volatile var isSpeakerMuted = false

    /** 发送音频电平 (0.0 ~ 1.0, RMS 归一化) */
    private val _sendAudioLevel = MutableStateFlow(0f)
    val sendAudioLevel: StateFlow<Float> = _sendAudioLevel.asStateFlow()
    private var smoothedSendLevel = 0f

    /** 接收音频电平 (0.0 ~ 1.0, RMS 归一化) */
    private val _recvAudioLevel = MutableStateFlow(0f)
    val recvAudioLevel: StateFlow<Float> = _recvAudioLevel.asStateFlow()
    private var smoothedRecvLevel = 0f

    /** 采集回调: 将 PCM 数据传给上层发送 */
    @Volatile private var onAudioCaptured: ((ByteArray) -> Unit)? = null

    /**
     * 音频事件回调
     */
    interface AudioCallback {
        /** 采集到音频帧，需要发送给队友 */
        fun onAudioCaptured(pcmData: ByteArray)
        /** 收到远端音频帧，需要播放 */
        fun onPlaybackReady(pcmData: ByteArray)
        /** 错误 */
        fun onError(error: String)
    }

    fun setOnAudioCaptured(callback: ((ByteArray) -> Unit)?) {
        onAudioCaptured = callback
    }

    /**
     * 启动音频管线
     */
    fun start() {
        if (isRunning.get()) return

        // 每次 start 都新建 scope（stop 会 cancel 旧 scope）
        scope = CoroutineScope(Dispatchers.IO)
        // 先设标志再启动协程，避免 IO 线程立即执行时读到 false
        isRunning.set(true)

        try {
            // 初始化 WebRTC APM
            processor.init(SAMPLE_RATE, 1)

            // 设置音频模式为通话模式
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

            // 启动采集线程
            startCapture()

            // 启动播放线程
            startPlayback()

            _state.value = State.RUNNING
            Timber.d("音频管线已启动")
        } catch (e: Exception) {
            Timber.e(e, "音频管线启动失败")
            _state.value = State.ERROR
        }
    }

    /**
     * 停止音频管线
     */
    fun stop() {
        isRunning.set(false)
        scope.cancel()

        try {
            audioRecord?.stop()
            audioRecord?.release()
            audioRecord = null
        } catch (e: Exception) {
            Timber.e(e, "释放 AudioRecord 失败")
        }

        try {
            audioTrack?.stop()
            audioTrack?.release()
            audioTrack = null
        } catch (e: Exception) {
            Timber.e(e, "释放 AudioTrack 失败")
        }

        processor.release()
        audioManager.mode = AudioManager.MODE_NORMAL
        _state.value = State.IDLE
        _sendAudioLevel.value = 0f
        smoothedSendLevel = 0f
        _recvAudioLevel.value = 0f
        smoothedRecvLevel = 0f
        Timber.d("音频管线已停止")
    }

    /** 接收音频帧计数，用于节流日志 */
    private var recvFrameCount = 0L

    /**
     * 接收远端音频数据，送入混音器播放
     */
    fun onRemoteAudioReceived(nodeId: String, pcmData: ByteArray) {
        if (!isRunning.get()) return

        // 更新接收音频电平
        val rawRms = AudioMixer.calculateRms(pcmData)
        val rawLevel = (rawRms / 8000.0).toFloat().coerceIn(0f, 1f)
        smoothedRecvLevel = 0.3f * rawLevel + 0.7f * smoothedRecvLevel
        _recvAudioLevel.value = smoothedRecvLevel
        recvFrameCount++

        // 每 50 帧 (2 秒) 打印一次，防止刷屏
//        if (recvFrameCount % 50 == 1L) {
//            Timber.d("接收电平[%d]: RMS=%.1f, level=%.3f, smoothed=%.3f, node=%s".format(recvFrameCount, rawRms, rawLevel, smoothedRecvLevel, nodeId))
//        }

        mixer.addStream(nodeId, pcmData)
    }

    // ==================== 内部方法 ====================

    private fun startCapture() {
        val minBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, CHANNEL_IN_MONO, AUDIO_FORMAT
        )
        val bufferSize = maxOf(minBufferSize, BUFFER_SIZE)

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE,
            CHANNEL_IN_MONO,
            AUDIO_FORMAT,
            bufferSize
        )

        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            throw IllegalStateException("AudioRecord 初始化失败")
        }

        audioRecord?.startRecording()
        Timber.d("AudioRecord 采集已启动: bufferSize=$bufferSize")

        scope.launch {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ByteArray(FRAME_SIZE)
            var capFrames = 0L

            Timber.d("采集线程已启动")
            while (isRunning.get()) {
                val bytesRead = audioRecord?.read(buffer, 0, FRAME_SIZE) ?: -1
                if (bytesRead > 0) {
                    // 更新发送音频电平 (每5帧更新一次, 避免过度刷新UI)
                    if (capFrames % 5 == 0L) {
                        if (isMicMuted) {
                            smoothedSendLevel = 0f
                            _sendAudioLevel.value = 0f
                        } else {
                            val rawRms = AudioMixer.calculateRms(buffer.copyOf(bytesRead))
                            val rawLevel = (rawRms / 8000.0).toFloat().coerceIn(0f, 1f)
                            smoothedSendLevel = 0.3f * rawLevel + 0.7f * smoothedSendLevel
                            _sendAudioLevel.value = smoothedSendLevel
                        }
                    }

                    // 每 50 帧 (2 秒) 打印一次，防止刷屏
//                    if (capFrames % 50 == 1L) {
//                        Timber.d("发送心跳[%d]: smoothed=%.3f, muted=%b, callback=%b, bytesRead=%d".format(capFrames, smoothedSendLevel, isMicMuted, onAudioCaptured != null, bytesRead))
//                    }

                    if (!isMicMuted) {
                        val frameData = buffer.copyOf(bytesRead)
                        val processed = processor.process(frameData)
                        val isSpeech = processor.isSpeech(processed)

                        if (isSpeech) {
                            if (onAudioCaptured != null) {
                                onAudioCaptured?.invoke(processed)
                            }
                        }
                    }
                }
                capFrames++
            }
            Timber.d("采集线程退出")
        }
    }

    private fun startPlayback() {
        val minBufferSize = AudioTrack.getMinBufferSize(
            SAMPLE_RATE, CHANNEL_OUT_MONO, AUDIO_FORMAT
        )
        val bufferSize = maxOf(minBufferSize, BUFFER_SIZE)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        audioTrack = AudioTrack(
            attributes,
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(CHANNEL_OUT_MONO)
                .setEncoding(AUDIO_FORMAT)
                .build(),
            bufferSize,
            AudioTrack.MODE_STREAM,
            android.media.AudioManager.AUDIO_SESSION_ID_GENERATE
        )

        if (audioTrack?.state != AudioTrack.STATE_INITIALIZED) {
            throw IllegalStateException("AudioTrack 初始化失败")
        }

        audioTrack?.play()
        Timber.d("AudioTrack 播放已启动: bufferSize=$bufferSize")

        scope.launch {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val emptyFrame = ByteArray(FRAME_SIZE)

            while (isRunning.get()) {
                if (isSpeakerMuted) {
                    // 扬声器静音时仅保活音频流
                    audioTrack?.write(emptyFrame, 0, emptyFrame.size)
                } else {
                    val mixed = mixer.mix()
                    if (mixed.isNotEmpty()) {
                        audioTrack?.write(mixed, 0, mixed.size)
                    } else {
                        audioTrack?.write(emptyFrame, 0, emptyFrame.size)
                    }
                }
                mixer.cleanup()
            }
        }
    }
}