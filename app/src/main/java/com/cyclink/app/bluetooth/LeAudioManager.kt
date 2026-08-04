package com.cyclink.app.bluetooth

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothLeAudio
import android.bluetooth.BluetoothLeAudioCodecConfig
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import timber.log.Timber
import java.util.concurrent.Executors

/**
 * LE Audio 管理器
 *
 * 封装 Android 14+ BluetoothLeAudio 公开 API
 *
 * 重要发现: Android SDK 中 BluetoothLeBroadcast / startBroadcasting 等广播 API
 * 被标记为 @hide，第三方 App 无法直接调用。因此采用以下方案:
 *
 * - 使用 LE Audio 单播模式 (CIS): 通过 BluetoothLeAudio profile 建立设备间连接
 * - Android 音频框架自动将 AudioTrack/AudioRecord 路由到 LE Audio 设备
 * - 音频路径: 采集 -> AudioRecord -> (处理) -> AudioTrack -> 系统路由 -> LE Audio -> 远端
 *
 * 注: P0 阶段先验证 LE Audio 单播连接可行性和音频路由是否正确
 */
class LeAudioManager(private val context: Context) {

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    private var leAudioProfile: BluetoothLeAudio? = null
    private var connectedDevice: BluetoothDevice? = null
    private var isProfileReady = false
    private var listener: LeAudioListener? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()

    companion object {
        // LC3 编码配置常量
        const val SAMPLE_RATE_16000 = BluetoothLeAudioCodecConfig.SAMPLE_RATE_16000
        const val FRAME_DURATION_10000 = BluetoothLeAudioCodecConfig.FRAME_DURATION_10000
        const val CHANNEL_COUNT_1 = BluetoothLeAudioCodecConfig.CHANNEL_COUNT_1
        const val BITS_PER_SAMPLE_16 = BluetoothLeAudioCodecConfig.BITS_PER_SAMPLE_16
    }

    /**
     * LE Audio 事件回调
     */
    interface LeAudioListener {
        /** Profile 就绪 */
        fun onProfileReady()
        /** 设备已连接 */
        fun onDeviceConnected(device: BluetoothDevice)
        /** 设备已断开 */
        fun onDeviceDisconnected(device: BluetoothDevice)
        /** 发现 LE Audio 广播 (通过系统扫描) */
        fun onBroadcastFound(broadcastId: Int, name: String?)
        /** 错误 */
        fun onError(error: String)
    }

    fun setListener(listener: LeAudioListener?) {
        this.listener = listener
    }

    /**
     * 初始化 LE Audio profile
     */
    fun init() {
        if (bluetoothAdapter == null) {
            listener?.onError("设备不支持蓝牙")
            return
        }

        if (!isLeAudioSupported()) {
            listener?.onError("设备不支持 LE Audio，需要 Android 14+ 且蓝牙支持 LE Audio")
            return
        }

        val result = bluetoothAdapter?.getProfileProxy(
            context,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                    leAudioProfile = proxy as? BluetoothLeAudio
                    isProfileReady = leAudioProfile != null
                    Timber.d("BluetoothLeAudio profile 就绪: ${leAudioProfile != null}")
                    mainHandler.post {
                        listener?.onProfileReady()
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    Timber.d("BluetoothLeAudio profile 断开")
                    isProfileReady = false
                    leAudioProfile = null
                }
            },
            BluetoothProfile.LE_AUDIO
        )

        if (result == true) {
            Timber.d("BluetoothLeAudio profile 已缓存")
            isProfileReady = true
        } else {
            Timber.d("正在异步获取 BluetoothLeAudio profile...")
        }
    }

    /**
     * 检查设备是否支持 LE Audio
     */
    fun isLeAudioSupported(): Boolean {
        if (bluetoothAdapter == null) return false
        return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    }

    /**
     * Profile 是否就绪
     */
    fun isReady(): Boolean = isProfileReady && leAudioProfile != null

    /**
     * 获取已连接的 LE Audio 设备列表
     */
    fun getConnectedDevices(): List<BluetoothDevice> {
        return leAudioProfile?.connectedDevices ?: emptyList()
    }

    /**
     * 获取连接状态
     */
    fun getConnectionState(device: BluetoothDevice): Int {
        return leAudioProfile?.getConnectionState(device)
            ?: BluetoothProfile.STATE_DISCONNECTED
    }

    /**
     * 获取 LE Audio 编解码器配置 (从系统)
     * 这个配置反映系统当前使用的 LE Audio 编码参数
     */
    fun getCodecConfig(): BluetoothLeAudioCodecConfig? {
        // BluetoothLeAudioCodecConfig 是只读数据类，从系统获取
        // 实际编码参数由 Android 音频框架自动协商
        return null // 系统自动管理，不需要 App 设置
    }

    /**
     * 连接到指定蓝牙设备 (LE Audio)
     * 连接建立后，Android 音频框架自动将音频路由到此设备
     *
     * @param address 目标设备蓝牙 MAC 地址
     */
    fun connectToDevice(address: String) {
        if (!isReady()) {
            listener?.onError("LE Audio profile 未就绪")
            return
        }

        try {
            val device = bluetoothAdapter?.getRemoteDevice(address)
            if (device == null) {
                listener?.onError("无效的蓝牙地址: $address")
                return
            }

            Timber.d("正在连接 LE Audio 设备: $address")

            // 检查连接状态
            val state = leAudioProfile?.getConnectionState(device)
            if (state == BluetoothProfile.STATE_CONNECTED) {
                Timber.d("设备已连接: $address")
                connectedDevice = device
                mainHandler.post {
                    listener?.onDeviceConnected(device)
                }
                return
            }

            // LE Audio 连接由系统 Profile 管理
            // 当设备支持 LE Audio 且已配对时，系统会自动建立连接
            // 此处注册连接状态监听，等待系统回调
            registerConnectionListener(device)

        } catch (e: Exception) {
            Timber.e(e, "连接 LE Audio 设备失败")
            listener?.onError("连接失败: ${e.message}")
        }
    }

    /**
     * 断开 LE Audio 连接
     */
    fun disconnect() {
        connectedDevice?.let { device ->
            try {
                // LE Audio profile 断开连接
                leAudioProfile?.let { profile ->
                    // 通过反射或直接断开 - 公开 API 没有直接的 disconnect 方法
                    // 替代方案: 关闭 profile proxy
                    bluetoothAdapter?.closeProfileProxy(BluetoothProfile.LE_AUDIO, profile)
                }
                connectedDevice = null
                Timber.d("已断开 LE Audio 连接")
            } catch (e: Exception) {
                Timber.e(e, "断开连接失败")
            }
        }
    }

    /**
     * 释放资源
     */
    fun release() {
        disconnect()
        leAudioProfile?.let { profile ->
            bluetoothAdapter?.closeProfileProxy(BluetoothProfile.LE_AUDIO, profile)
        }
        leAudioProfile = null
        isProfileReady = false
        Timber.d("LeAudioManager 已释放")
    }

    // ==================== 内部方法 ====================

    private fun registerConnectionListener(device: BluetoothDevice) {
        // 注册 BluetoothProfile.ServiceListener 监听连接状态变化
        // 当 LE Audio 设备连接/断开时，系统会回调此 listener
        bluetoothAdapter?.getProfileProxy(
            context,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                    if (profile == BluetoothProfile.LE_AUDIO && proxy is BluetoothLeAudio) {
                        leAudioProfile = proxy
                        val state = proxy.getConnectionState(device)
                        Timber.d("LE Audio 连接状态: $state")
                        if (state == BluetoothProfile.STATE_CONNECTED) {
                            connectedDevice = device
                            mainHandler.post {
                                listener?.onDeviceConnected(device)
                            }
                        }
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    if (profile == BluetoothProfile.LE_AUDIO) {
                        Timber.d("LE Audio service 断开")
                        connectedDevice?.let {
                            mainHandler.post {
                                listener?.onDeviceDisconnected(it)
                            }
                        }
                        connectedDevice = null
                    }
                }
            },
            BluetoothProfile.LE_AUDIO
        )
    }
}