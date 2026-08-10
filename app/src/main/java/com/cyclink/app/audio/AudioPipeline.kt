package com.cyclink.app.audio

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.Process
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.ConcurrentLinkedQueue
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
class AudioPipeline(
    private val context: Context,
    private val audioManager: AudioManager
) {

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHANNEL_IN_MONO = AudioFormat.CHANNEL_IN_MONO   // 16, 用于 AudioRecord
        const val CHANNEL_OUT_MONO = AudioFormat.CHANNEL_OUT_MONO // 4,  用于 AudioTrack
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        const val FRAME_MS = 40
        const val FRAME_SIZE = (SAMPLE_RATE * 2 * FRAME_MS) / 1000 // 1280 bytes  (16-bit mono)
        const val BUFFER_SIZE = FRAME_SIZE * 4 // 4 帧缓冲
        private const val MIN_JITTER_FRAMES = 3  // jitter 预缓冲 120ms
        private const val MAX_JITTER_FRAMES = 10 // jitter 最大 400ms
    }

    enum class State {
        IDLE, RUNNING, ERROR
    }

    private var scope = CoroutineScope(Dispatchers.IO)
    private val mixer = AudioMixer()
    private val processor = WebRtcAudioProcessor()
    private val isRunning = AtomicBoolean(false)

    // 播放 jitter buffer：平滑网络抖动，消除断流爆音
    private val jitterBuffer = ConcurrentLinkedQueue<ByteArray>()
    private var lastPlayedFrame = ByteArray(FRAME_SIZE)
    private var jitterPreBuffered = false  // 是否已完成预缓冲

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    private val _state = MutableStateFlow(State.IDLE)
    val state: StateFlow<State> = _state.asStateFlow()

    /** 麦克风静音状态 */
    @Volatile var isMicMuted = false
    /** 扬声器静音状态 */
    @Volatile var isSpeakerMuted = false

    /** 扬声器模式 (true=外放, false=听筒) */
    private val _isSpeakerphoneOn = MutableStateFlow(true)
    val isSpeakerphoneOn: StateFlow<Boolean> = _isSpeakerphoneOn.asStateFlow()

    /** 蓝牙耳机是否已连接 */
    private val _isBluetoothHeadsetConnected = MutableStateFlow(false)
    val isBluetoothHeadsetConnected: StateFlow<Boolean> = _isBluetoothHeadsetConnected.asStateFlow()

    /** BluetoothHeadset profile 代理 */
    private var bluetoothHeadset: BluetoothHeadset? = null

    /** 音频设备热插拔监听 */
    private val deviceCallbackHandler = Handler(Looper.getMainLooper())
    private var audioDeviceCallback: AudioDeviceCallback? = null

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
    @Suppress("DEPRECATION")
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

            // 默认使用扬声器外放（骑行场景不需要听筒）
            audioManager.isSpeakerphoneOn = true
            _isSpeakerphoneOn.value = true

            // 初始化蓝牙耳机路由
            initBluetoothRouting()

            // 启动采集线程
            startCapture()

            // 启动播放线程
            startPlayback()

            _state.value = State.RUNNING
            Timber.d("音频管线已启动 (扬声器=${audioManager.isSpeakerphoneOn}, BT耳机=${_isBluetoothHeadsetConnected.value})")
        } catch (e: Exception) {
            Timber.e(e, "音频管线启动失败")
            _state.value = State.ERROR
        }
    }

    /**
     * 停止音频管线
     */
    @Suppress("DEPRECATION")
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

        // 停止蓝牙 SCO 并释放 headset profile
        releaseBluetoothRouting()

        audioManager.mode = AudioManager.MODE_NORMAL
        audioManager.isSpeakerphoneOn = false
        _isSpeakerphoneOn.value = false

        jitterBuffer.clear()
        jitterPreBuffered = false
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

        // 加入 jitter buffer，超出上限丢弃最旧帧
        if (jitterBuffer.size >= MAX_JITTER_FRAMES) {
            jitterBuffer.poll()
        }
        jitterBuffer.offer(pcmData.copyOf())
    }

    /**
     * 切换扬声器/听筒模式
     * @return 切换后是否为扬声器模式
     */
    @Suppress("DEPRECATION")
    fun toggleSpeakerphone(): Boolean {
        // 蓝牙耳机连接时不切换扬声器（音频已在蓝牙路由）
        if (_isBluetoothHeadsetConnected.value) {
            Timber.d("蓝牙耳机已连接，忽略扬声器切换")
            return false
        }
        val newState = !audioManager.isSpeakerphoneOn
        audioManager.isSpeakerphoneOn = newState
        _isSpeakerphoneOn.value = newState
        Timber.d("音频输出切换: ${if (newState) "扬声器" else "听筒"}")
        return newState
    }

    // ==================== 音频路由 ====================

    /**
     * 初始化音频路由
     * 1. 注册 AudioDeviceCallback 监听有线/蓝牙耳机热插拔
     * 2. 注册 BluetoothHeadset profile 检测已连接的蓝牙耳机
     */
    @Suppress("DEPRECATION")
    private fun initBluetoothRouting() {
        // 注册音频设备热插拔回调
        audioDeviceCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                for (device in addedDevices) {
                    when (device.type) {
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> {
                            Timber.d("蓝牙音频设备已连接: ${device.productName} (type=${device.type})")
                            _isBluetoothHeadsetConnected.value = true
                            startBluetoothSco()
                        }
                        AudioDeviceInfo.TYPE_WIRED_HEADSET,
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> {
                            Timber.d("有线耳机已插入: ${device.productName}，系统自动路由")
                            // 有线耳机由 Android 系统自动路由，无需手动干预
                        }
                    }
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                for (device in removedDevices) {
                    when (device.type) {
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> {
                            Timber.d("蓝牙音频设备已断开: ${device.productName}")
                            _isBluetoothHeadsetConnected.value = false
                            stopBluetoothSco()
                        }
                        AudioDeviceInfo.TYPE_WIRED_HEADSET,
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> {
                            Timber.d("有线耳机已拔出: ${device.productName}")
                            // 系统自动切回扬声器
                        }
                    }
                }
            }
        }
        audioManager.registerAudioDeviceCallback(audioDeviceCallback!!, deviceCallbackHandler)

        // 注册 BluetoothHeadset profile 检测启动时已连接的蓝牙耳机
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: run {
            Timber.d("设备不支持蓝牙")
            return
        }

        adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                if (profile != BluetoothProfile.HEADSET) return
                bluetoothHeadset = proxy as? BluetoothHeadset ?: return
                Timber.d("BluetoothHeadset profile 就绪")

                val devices = bluetoothHeadset?.connectedDevices ?: emptyList()
                if (devices.isNotEmpty()) {
                    Timber.d("检测到已连接的蓝牙耳机: ${devices.map { "${it.name}(${it.address})" }}")
                    _isBluetoothHeadsetConnected.value = true
                    startBluetoothSco()
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                if (profile != BluetoothProfile.HEADSET) return
                Timber.d("BluetoothHeadset profile 断开")
                bluetoothHeadset = null
            }
        }, BluetoothProfile.HEADSET)
    }

    /**
     * 启动蓝牙 SCO 音频路由
     */
    @Suppress("DEPRECATION")
    private fun startBluetoothSco() {
        try {
            audioManager.isBluetoothScoOn = true
            audioManager.startBluetoothSco()
            Timber.d("蓝牙 SCO 已启动，音频路由到耳机")
        } catch (e: Exception) {
            Timber.e(e, "启动蓝牙 SCO 失败")
        }
    }

    /**
     * 停止蓝牙 SCO，恢复扬声器路由
     */
    @Suppress("DEPRECATION")
    private fun stopBluetoothSco() {
        try {
            audioManager.stopBluetoothSco()
            audioManager.isBluetoothScoOn = false
            // 蓝牙断开后路由回扬声器
            audioManager.isSpeakerphoneOn = true
            _isSpeakerphoneOn.value = true
            Timber.d("蓝牙 SCO 已停止，音频路由回扬声器")
        } catch (e: Exception) {
            Timber.e(e, "停止蓝牙 SCO 失败")
        }
    }

    /**
     * 释放音频路由资源
     */
    @Suppress("DEPRECATION")
    private fun releaseBluetoothRouting() {
        audioDeviceCallback?.let {
            audioManager.unregisterAudioDeviceCallback(it)
        }
        audioDeviceCallback = null

        try {
            audioManager.stopBluetoothSco()
            audioManager.isBluetoothScoOn = false
        } catch (e: Exception) {
            Timber.e(e, "停止蓝牙 SCO 失败")
        }
        bluetoothHeadset?.let { headset ->
            val adapter = BluetoothAdapter.getDefaultAdapter()
            adapter?.closeProfileProxy(BluetoothProfile.HEADSET, headset)
        }
        bluetoothHeadset = null
        _isBluetoothHeadsetConnected.value = false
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
                        // TODO 临时跳过 WebRTC 处理，测试原始音频质量
                        // val processed = processor.process(frameData)
                        // val isSpeech = processor.isSpeech(processed)
                        // if (isSpeech) {
                        //     onAudioCaptured?.invoke(processed)
                        // }
                        onAudioCaptured?.invoke(frameData)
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
            var playFrames = 0L

            while (isRunning.get()) {
                if (isSpeakerMuted) {
                    // 扬声器静音时仅保活音频流，清空 jitter buffer 防止堆积
                    jitterBuffer.clear()
                    jitterPreBuffered = false
                    audioTrack?.write(emptyFrame, 0, emptyFrame.size)
                    kotlinx.coroutines.delay(FRAME_MS.toLong())
                    continue
                }

                // jitter buffer 预缓冲：攒够 3 帧 (120ms) 再开始播放
                if (!jitterPreBuffered) {
                    if (jitterBuffer.size >= MIN_JITTER_FRAMES) {
                        jitterPreBuffered = true
                        Timber.d("Jitter buffer 预缓冲完成: ${jitterBuffer.size} 帧")
                    } else {
                        kotlinx.coroutines.delay(FRAME_MS.toLong())
                        continue
                    }
                }

                val frame = jitterBuffer.poll()
                if (frame != null) {
                    lastPlayedFrame = frame
                    audioTrack?.write(frame, 0, frame.size)
                    playFrames++
                } else {
                    // 网络断流：重复上一帧，保持音频流连续，不写静音
                    audioTrack?.write(lastPlayedFrame, 0, lastPlayedFrame.size)
                    // 连续 500ms 无数据时打印警告并重新预缓冲
                    val starvedFrames = jitterBuffer.size
                    if (starvedFrames == 0 && playFrames > 0 && playFrames % 25 == 0L) {
                        Timber.w("Jitter buffer 断流: 已连续用上一帧填充 1s")
                    }
                }
            }
        }
    }
}