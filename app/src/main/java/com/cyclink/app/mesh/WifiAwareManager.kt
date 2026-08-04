package com.cyclink.app.mesh

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareSession
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import timber.log.Timber
import java.nio.charset.StandardCharsets

/**
 * Wi-Fi Aware (NAN) 管理器
 *
 * 负责通过 Wi-Fi Aware 协议进行设备发现和连接
 * Android 8.0+ 支持，但国内厂商 ROM 可能禁用
 *
 * 服务名统一使用 "Cyclink"，PIN 码通过 serviceSpecificInfo 传递
 * 发现后通过 sendMessage 进行 PIN 验证和 Network Key 交换
 */
class WifiAwareManager(private val context: Context) {

    private val wifiAwareManager: WifiAwareManager? =
        context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager

    private var wifiAwareSession: WifiAwareSession? = null
    private var discoverySession: android.net.wifi.aware.DiscoverySession? = null
    private var currentPin: String = ""
    private var isLeader = false
    private var listener: WifiAwareListener? = null

    private val handler = Handler(Looper.getMainLooper())

    companion object {
        private const val SERVICE_NAME = "Cyclink"
        private const val MESSAGE_ID_PIN_VERIFY = 1
        private const val MESSAGE_ID_ACK = 2
        private const val MESSAGE_ID_BT_ADDRESS = 3 // 交换蓝牙 MAC 地址
    }

    // 本机蓝牙 MAC 地址
    private val localBtAddress: String by lazy {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        btManager?.adapter?.address ?: "00:00:00:00:00:00"
    }

    /**
     * 发现事件回调接口
     */
    interface WifiAwareListener {
        /** 发现对等设备 */
        fun onPeerDiscovered(peerHandle: PeerHandle, pin: String)
        /** 收到消息 */
        fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray, messageId: Int)
        /** 收到对等设备的蓝牙地址 */
        fun onPeerBtAddress(peerHandle: PeerHandle, btAddress: String)
        /** 对等设备断开 */
        fun onPeerLost(peerHandle: PeerHandle)
        /** 错误 */
        fun onError(error: String)
    }

    fun setListener(listener: WifiAwareListener?) {
        this.listener = listener
    }

    /**
     * 检查设备是否支持 Wi-Fi Aware
     */
    fun isAvailable(): Boolean {
        return wifiAwareManager?.isAvailable == true
    }

    /**
     * 开始发布服务（Leader 端）
     * @param pin 6 位数字 PIN 码
     */
    fun startPublishing(pin: String) {
        if (!isAvailable()) {
            listener?.onError("Wi-Fi Aware 不可用")
            return
        }
        currentPin = pin
        isLeader = true

        val attachCallback = object : AttachCallback() {
            override fun onAttached(session: WifiAwareSession) {
                try {
                    Timber.d("Wi-Fi Aware 已连接")
                    wifiAwareSession = session
                    createPublishSession(session, pin)
                } catch (e: SecurityException) {
                    Timber.e(e, "Wi-Fi Aware 权限不足")
                    listener?.onError("权限不足: 需要位置和附近设备权限")
                } catch (e: Exception) {
                    Timber.e(e, "Wi-Fi Aware 发布失败")
                    listener?.onError("发布失败: ${e.message}")
                }
            }

            override fun onAttachFailed() {
                Timber.e("Wi-Fi Aware 连接失败")
                listener?.onError("Wi-Fi Aware 连接失败")
            }
        }

        try {
            wifiAwareManager?.attach(attachCallback, handler)
        } catch (e: SecurityException) {
            Timber.e(e, "Wi-Fi Aware attach 权限不足")
            listener?.onError("Wi-Fi Aware 权限不足，将使用蓝牙发现")
        } catch (e: Exception) {
            Timber.e(e, "Wi-Fi Aware attach 失败")
            listener?.onError("Wi-Fi Aware 不可用: ${e.message}")
        }
    }

    /**
     * 开始发现服务（Member 端）
     * @param pin 6 位数字 PIN 码
     */
    fun startDiscovery(pin: String) {
        if (!isAvailable()) {
            listener?.onError("Wi-Fi Aware 不可用")
            return
        }
        currentPin = pin
        isLeader = false

        val attachCallback = object : AttachCallback() {
            override fun onAttached(session: WifiAwareSession) {
                try {
                    Timber.d("Wi-Fi Aware 已连接，开始订阅")
                    wifiAwareSession = session
                    createSubscribeSession(session, pin)
                } catch (e: SecurityException) {
                    Timber.e(e, "Wi-Fi Aware 权限不足")
                    listener?.onError("权限不足: 需要位置和附近设备权限")
                } catch (e: Exception) {
                    Timber.e(e, "Wi-Fi Aware 订阅失败")
                    listener?.onError("订阅失败: ${e.message}")
                }
            }

            override fun onAttachFailed() {
                Timber.e("Wi-Fi Aware 连接失败")
                listener?.onError("Wi-Fi Aware 连接失败")
            }
        }

        try {
            wifiAwareManager?.attach(attachCallback, handler)
        } catch (e: SecurityException) {
            Timber.e(e, "Wi-Fi Aware attach 权限不足")
            listener?.onError("Wi-Fi Aware 权限不足，将使用蓝牙发现")
        } catch (e: Exception) {
            Timber.e(e, "Wi-Fi Aware attach 失败")
            listener?.onError("Wi-Fi Aware 不可用: ${e.message}")
        }
    }

    /**
     * 发送消息给对等设备
     */
    fun sendMessage(peerHandle: PeerHandle, messageId: Int, data: ByteArray) {
        try {
            discoverySession?.sendMessage(peerHandle, messageId, data)
            Timber.d("消息已发送: id=$messageId, 大小=${data.size}")
        } catch (e: Exception) {
            Timber.e(e, "发送消息失败")
        }
    }

    /**
     * 停止
     */
    fun stop() {
        try {
            discoverySession?.close()
            discoverySession = null
            wifiAwareSession?.close()
            wifiAwareSession = null
            Timber.d("Wi-Fi Aware 已停止")
        } catch (e: Exception) {
            Timber.e(e, "停止 Wi-Fi Aware 失败")
        }
    }

    // ==================== 内部方法 ====================

    private fun createPublishSession(session: WifiAwareSession, pin: String) {
        try {
            val pinBytes = pin.toByteArray(StandardCharsets.UTF_8)

            val config = PublishConfig.Builder()
                .setServiceName(SERVICE_NAME)
                .setServiceSpecificInfo(pinBytes)
                .build()

            val callback = createDiscoveryCallback()
            session.publish(config, callback, handler)
        } catch (e: SecurityException) {
            Timber.e(e, "发布服务失败: 权限不足")
            listener?.onError("权限不足: 请授予位置权限后重试")
        } catch (e: Exception) {
            Timber.e(e, "发布服务失败")
            listener?.onError("发布失败: ${e.message}")
        }
    }

    private fun createSubscribeSession(session: WifiAwareSession, pin: String) {
        try {
            val config = SubscribeConfig.Builder()
                .setServiceName(SERVICE_NAME)
                .build()

            val callback = createDiscoveryCallback()
            session.subscribe(config, callback, handler)
        } catch (e: SecurityException) {
            Timber.e(e, "订阅服务失败: 权限不足")
            listener?.onError("权限不足: 请授予位置权限后重试")
        } catch (e: Exception) {
            Timber.e(e, "订阅服务失败")
            listener?.onError("订阅失败: ${e.message}")
        }
    }

    private fun createDiscoveryCallback(): DiscoverySessionCallback {
        return object : DiscoverySessionCallback() {

            override fun onPublishStarted(session: android.net.wifi.aware.PublishDiscoverySession) {
                Timber.d("服务发布已开始")
                discoverySession = session
            }

            override fun onSubscribeStarted(session: android.net.wifi.aware.SubscribeDiscoverySession) {
                Timber.d("服务订阅已开始")
                discoverySession = session
            }

            override fun onServiceDiscovered(
                peerHandle: PeerHandle,
                serviceSpecificInfo: ByteArray,
                matchFilter: List<ByteArray>
            ) {
                val discoveredPin = String(serviceSpecificInfo, StandardCharsets.UTF_8)
                Timber.d("发现服务: PIN=$discoveredPin")

                if (isLeader) {
                    // Leader 端: 收到 Member 的发现请求
                    // 注意: 订阅者的 serviceSpecificInfo 为空，无法从中读取 PIN
                    // PIN 验证由 Member 端完成（比对 Leader 发布的 PIN），Leader 信任服务名匹配
                    Timber.d("收到 Member 发现请求, PIN=$discoveredPin")
                    listener?.onPeerDiscovered(peerHandle, discoveredPin)
                    // 发送 ACK 确认
                    sendMessage(peerHandle, MESSAGE_ID_ACK, "OK".toByteArray())
                    // 发送本机蓝牙地址
                    sendMessage(peerHandle, MESSAGE_ID_BT_ADDRESS,
                        localBtAddress.toByteArray(StandardCharsets.UTF_8))
                } else {
                    // Member 端: 发现 Leader 的服务
                    if (discoveredPin == currentPin) {
                        Timber.d("找到匹配的队伍: $discoveredPin")
                        listener?.onPeerDiscovered(peerHandle, discoveredPin)
                        // 发送本机蓝牙地址
                        sendMessage(peerHandle, MESSAGE_ID_BT_ADDRESS,
                            localBtAddress.toByteArray(StandardCharsets.UTF_8))
                    }
                }
            }

            override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                val msgStr = String(message, StandardCharsets.UTF_8)
                Timber.d("收到消息: size=${message.size}, content=$msgStr")

                // 检查是否是蓝牙地址消息
                if (message.size == 17 && message[2].toInt() == ':'.code) {
                    // 看起来像 MAC 地址
                    listener?.onPeerBtAddress(peerHandle, msgStr)
                } else {
                    listener?.onMessageReceived(peerHandle, message, 0)
                }
            }

            override fun onMessageSendSucceeded(messageId: Int) {
                Timber.d("消息发送成功: id=$messageId")
            }

            override fun onMessageSendFailed(messageId: Int) {
                Timber.e("消息发送失败: id=$messageId")
                listener?.onError("消息发送失败: id=$messageId")
            }

            override fun onServiceLost(peerHandle: PeerHandle, reason: Int) {
                Timber.d("对等设备断开: reason=$reason")
                listener?.onPeerLost(peerHandle)
            }
        }
    }
}