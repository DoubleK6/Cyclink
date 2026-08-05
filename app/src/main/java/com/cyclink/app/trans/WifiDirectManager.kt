package com.cyclink.app.trans

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.MacAddress
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import timber.log.Timber
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wi-Fi Direct P2P 管理器
 *
 * 负责 Wi-Fi Direct 建组、设备发现和连接。
 * Leader 调用 createGroup() 成为 Group Owner，
 * Member 通过 discoverPeers() 找到 Leader 并 connect()。
 *
 * Group Owner IP 恒为 192.168.49.1（Android 规范），
 * 配合固定 TCP 端口即可建立 Socket 连接，无需 BLE 交换连接信息。
 */
class WifiDirectManager(private val context: Context) {

    private val wifiP2pManager: WifiP2pManager? =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager

    private var channel: WifiP2pManager.Channel? = null
    private var listener: WifiDirectListener? = null

    private var isGroupOwner = false
    private var connectedCount = AtomicInteger(0)
    @Volatile private var wifiP2pEnabled = false
    private var localP2pMac: String? = null
    private var goIpAddress: String = GO_IP
    @Volatile private var isDiscoveringOrConnecting = false

    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        /** Wi-Fi Direct Group Owner 固定 IP */
        const val GO_IP = "192.168.49.1"
        /** TCP 音频端口 */
        const val AUDIO_PORT = 12345
        /** discoverPeers 重试间隔 (ms) */
        private const val DISCOVERY_RETRY_MS = 5000L
        /** 不限制重试，仅打印警告 */
        private const val DISCOVERY_WARN_COUNT = 20
    }

    /**
     * Wi-Fi Direct 事件回调
     */
    interface WifiDirectListener {
        /** Wi-Fi Direct 启用/禁用 */
        fun onWifiP2pEnabled(enabled: Boolean)
        /** Leader 建组成功 */
        fun onGroupCreated()
        /** Wi-Fi Direct 连接建立 */
        fun onConnected()
        /** Wi-Fi Direct 断开 */
        fun onDisconnected()
        /** 本机 P2P MAC 地址已就绪 (可写入 BLE 广播供 Member 直连) */
        fun onP2pMacReady(mac: String) {}
        /** 错误 */
        fun onError(error: String)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    wifiP2pEnabled = state == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    Timber.d("Wi-Fi Direct 状态: ${if (wifiP2pEnabled) "已启用" else "已禁用"} (state=$state)")
                    mainHandler.post { listener?.onWifiP2pEnabled(wifiP2pEnabled) }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    Timber.d("Wi-Fi Direct peers 变化")
                    if (connectedCount.get() == 0 && !isGroupOwner) {
                        requestPeers()
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val networkInfo = intent.getParcelableExtra<NetworkInfo>(
                        WifiP2pManager.EXTRA_NETWORK_INFO
                    )
                    if (networkInfo?.isConnected == true) {
                        Timber.d("Wi-Fi Direct 已连接")
                        connectedCount.incrementAndGet()
                        // 获取 Group Owner IP
                        requestConnectionInfo()
                    } else {
                        Timber.d("Wi-Fi Direct 已断开")
                        connectedCount.set(0)
                        mainHandler.post { listener?.onDisconnected() }
                        // Member 逐个试设备: 连到非 GO 设备后被断开，继续试下一个
                        if (!isGroupOwner && pendingDevices.isNotEmpty() && pendingIndex < pendingDevices.size) {
                            mainHandler.post { tryNextDevice() }
                        } else {
                            // 没有待试设备了，释放标志让 WIFI_P2P_PEERS_CHANGED 可以触发新发现
                            isDiscoveringOrConnecting = false
                        }
                    }
                }
                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                    val device = intent.getParcelableExtra<WifiP2pDevice>(
                        WifiP2pManager.EXTRA_WIFI_P2P_DEVICE
                    )
                    val newMac = device?.deviceAddress
                    // 排除 Android 隐私占位 MAC，只在首次获取到真实 MAC 时通知
                    if (newMac != null && newMac != "02:00:00:00:00:00"
                        && newMac != localP2pMac) {
                        localP2pMac = newMac
                        Timber.d("本机 Wi-Fi Direct MAC: $localP2pMac, 状态: ${device?.status}")
                        mainHandler.post { listener?.onP2pMacReady(newMac) }
                    }
                }
            }
        }
    }

    private var isInitialized = false

    fun setListener(listener: WifiDirectListener?) {
        this.listener = listener
    }

    /**
     * 初始化 Wi-Fi Direct
     */
    fun init() {
        if (isInitialized) return
        channel = wifiP2pManager?.initialize(context, Looper.getMainLooper()) {
            Timber.e("Wi-Fi Direct 初始化失败: 框架丢失")
            listener?.onError("Wi-Fi Direct 初始化失败")
        } ?: return

        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        context.registerReceiver(receiver, filter)
        isInitialized = true
        Timber.d("Wi-Fi Direct 已初始化")
    }

    /**
     * Leader: 创建 Wi-Fi Direct Group
     */
    fun createGroup() {
        if (wifiP2pManager == null || channel == null) {
            listener?.onError("Wi-Fi Direct 不可用")
            return
        }

        wifiP2pManager.createGroup(channel!!, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                isGroupOwner = true
                Timber.d("Wi-Fi Direct Group 创建成功")
                mainHandler.post {
                    listener?.onGroupCreated()
                    // 建组后查询 Group Info 获取真实 P2P MAC，作为广播回调的补充
                    requestGroupInfoForMac()
                }
            }
            override fun onFailure(reason: Int) {
                val msg = when (reason) {
                    WifiP2pManager.BUSY -> "Wi-Fi Direct 忙碌"
                    WifiP2pManager.ERROR -> "Wi-Fi Direct 错误"
                    else -> "创建失败: reason=$reason"
                }
                Timber.e("Wi-Fi Direct Group 创建失败: $msg")
                mainHandler.post { listener?.onError(msg) }
            }
        })
    }

    /**
     * Leader: 创建 Wi-Fi Direct Group（带 BUSY 重试）
     * BLE 扫描可能占用 2.4GHz 射频导致首次 createGroup 返回 BUSY
     */
    fun createGroupWithRetry() {
        createGroupWithRetry(0)
    }

    private fun createGroupWithRetry(retryCount: Int) {
        if (retryCount >= 5) {
            listener?.onError("Wi-Fi Direct 创建失败，已重试5次")
            return
        }

        Timber.d("Wi-Fi Direct Group 创建尝试 ${retryCount + 1}/5")
        wifiP2pManager?.createGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                isGroupOwner = true
                Timber.d("Wi-Fi Direct Group 创建成功${if (retryCount > 0) " (第${retryCount + 1}次尝试)" else ""}")
                mainHandler.post {
                    listener?.onGroupCreated()
                    requestGroupInfoForMac()
                }
            }
            override fun onFailure(reason: Int) {
                val msg = when (reason) {
                    WifiP2pManager.BUSY -> {
                        Timber.w("Wi-Fi Direct 忙碌，${retryCount + 1}/5 次后重试...")
                        // BUSY 时先 cancel 当前操作再重试
                        wifiP2pManager?.cancelConnect(channel, null)
                        mainHandler.postDelayed(
                            { createGroupWithRetry(retryCount + 1) },
                            3000L
                        )
                        return
                    }
                    WifiP2pManager.ERROR -> "Wi-Fi Direct 错误"
                    else -> "创建失败: reason=$reason"
                }
                Timber.e("Wi-Fi Direct Group 创建失败: $msg")
                mainHandler.post { listener?.onError(msg) }
            }
        })
    }

    /**
     * Member: 开始发现 Wi-Fi Direct 设备
     */
    /** BLE 发现到的 Leader BT MAC + PIN，用于 TCP 验证 */
    private var verifyPin: String? = null

    fun startDiscovery(pin: String? = null) {
        verifyPin = pin
        Timber.d("Wi-Fi Direct 开始发现, 验证 PIN: $pin")
        if (wifiP2pEnabled) {
            discoverPeersWithRetry(0)
        } else {
            Timber.d("Wi-Fi Direct 未启用，等待就绪...")
            mainHandler.postDelayed({
                if (wifiP2pEnabled) {
                    discoverPeersWithRetry(0)
                } else {
                    Timber.w("Wi-Fi Direct 仍未就绪，强制尝试")
                    discoverPeersWithRetry(0)
                }
            }, 2000L)
        }
    }

    private fun discoverPeersWithRetry(retryCount: Int) {
        if (connectedCount.get() > 0 || isGroupOwner) return
        if (retryCount == 0 && isDiscoveringOrConnecting) return

        if (wifiP2pManager == null || channel == null) return

        if (retryCount % DISCOVERY_WARN_COUNT == 0 && retryCount > 0) {
            Timber.w("Wi-Fi Direct 仍在搜索 Leader (已尝试 ${retryCount} 次)...")
        }

        wifiP2pManager.discoverPeers(channel!!, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Timber.d("Wi-Fi Direct 发现已启动 (第${retryCount + 1}次)")
            }
            override fun onFailure(reason: Int) {
                if (reason == WifiP2pManager.BUSY) {
                    wifiP2pManager?.cancelConnect(channel, null)
                }
                mainHandler.postDelayed(
                    { discoverPeersWithRetry(retryCount + 1) },
                    DISCOVERY_RETRY_MS
                )
            }
        })
    }

    /** 待尝试的设备队列 */
    private val pendingDevices = mutableListOf<WifiP2pDevice>()
    private var pendingIndex = 0

    private fun requestPeers() {
        if (wifiP2pManager == null || channel == null) return
        if (connectedCount.get() > 0 || isGroupOwner) return
        if (isDiscoveringOrConnecting) return
        isDiscoveringOrConnecting = true

        wifiP2pManager.requestPeers(channel!!) { peers: WifiP2pDeviceList? ->
            val deviceList = peers?.deviceList ?: emptyList()
            Timber.d("发现 ${deviceList.size} 个 Wi-Fi Direct 设备")

            // 过滤: 排除占位 MAC 和打印机
            val available = deviceList.filter {
                val isPlaceholderMac = it.deviceAddress == "00:00:00:00:00:00"
                        || it.deviceAddress == "02:00:00:00:00:00"
                val isPrinter = it.deviceName.startsWith("DIRECT-") || it.deviceName.startsWith("EPSON")
                (it.status == WifiP2pDevice.AVAILABLE || it.status == WifiP2pDevice.INVITED)
                        && !isPlaceholderMac
                        && it.deviceName.isNotBlank()
            }.sortedBy {
                // 非打印机优先
                if (it.deviceName.startsWith("DIRECT-") || it.deviceName.startsWith("EPSON")) 1 else 0
            }

            for (d in available) {
                Timber.d("  -> ${d.deviceName} (${d.deviceAddress})")
            }

            if (available.isNotEmpty()) {
                pendingDevices.clear()
                pendingDevices.addAll(available)
                pendingIndex = 0
                tryNextDevice()
            } else {
                Timber.d("无可连接设备，重新发现")
                isDiscoveringOrConnecting = false
                mainHandler.postDelayed({ discoverPeersWithRetry(0) }, DISCOVERY_RETRY_MS)
            }
        }
    }

    /** 逐个尝试设备，连接成功后 TCP 验证 */
    private fun tryNextDevice() {
        if (pendingIndex >= pendingDevices.size) {
            Timber.d("所有设备已尝试，重新发现")
            pendingDevices.clear()
            isDiscoveringOrConnecting = false
            mainHandler.postDelayed({ discoverPeersWithRetry(0) }, DISCOVERY_RETRY_MS)
            return
        }
        val device = pendingDevices[pendingIndex]
        pendingIndex++
        Timber.d("尝试 Wi-Fi Direct 连接 [${pendingIndex}/${pendingDevices.size}]: ${device.deviceName} (${device.deviceAddress})")
        connectToDevice(device)
    }

    /** 当前连接的设备验证失败，尝试下一个 */
    fun verifyFailedTryNext() {
        Timber.d("验证失败，断开当前连接尝试下一个设备")
        if (wifiP2pManager != null && channel != null) {
            wifiP2pManager.removeGroup(channel, null)
        }
        isDiscoveringOrConnecting = false
        mainHandler.postDelayed({ discoverPeersWithRetry(0) }, DISCOVERY_RETRY_MS)
    }

    /**
     * TCP 验证: 连接 GO_IP:12345 并发送验证消息
     * @return true 表示验证通过
     */
    fun tcpVerify(): Boolean {
        if (verifyPin == null) return true // 无 PIN 则跳过验证
        try {
            val socket = java.net.Socket()
            socket.connect(java.net.InetSocketAddress(GO_IP, AUDIO_PORT), 3000)
            val msg = "CYCLINK:VERIFY:$verifyPin\n"
            socket.outputStream.write(msg.toByteArray())
            socket.outputStream.flush()
            val response = ByteArray(32)
            val len = socket.inputStream.read(response)
            socket.close()
            val respStr = if (len > 0) String(response, 0, len).trim() else ""
            Timber.d("TCP 验证响应: '$respStr'")
            return respStr == "CYCLINK:OK"
        } catch (e: Exception) {
            Timber.d("TCP 验证失败: ${e.message}")
            return false
        }
    }

    private fun connectToDevice(device: WifiP2pDevice) {
        if (wifiP2pManager == null || channel == null) return

        val mac = MacAddress.fromString(device.deviceAddress)
        val config = WifiP2pConfig.Builder()
            .setDeviceAddress(mac)
            .build()

        wifiP2pManager.connect(channel!!, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Timber.d("Wi-Fi Direct 连接请求已发送: ${device.deviceName}")
            }
            override fun onFailure(reason: Int) {
                Timber.e("Wi-Fi Direct 连接失败: reason=$reason (${device.deviceName}), 尝试下一个")
                mainHandler.postDelayed({ tryNextDevice() }, 500L)
            }
        })
    }

    /**
     * 建组后通过 requestGroupInfo 获取 GO 的真实 P2P MAC
     * 作为 WIFI_P2P_THIS_DEVICE_CHANGED 广播的备用路径
     */
    private fun requestGroupInfoForMac() {
        if (wifiP2pManager == null || channel == null || !isGroupOwner) return
        try {
            wifiP2pManager.requestGroupInfo(channel!!) { group: WifiP2pGroup? ->
                val goDevice = group?.owner ?: return@requestGroupInfo
                val mac = goDevice.deviceAddress
                if (mac != null && mac != "02:00:00:00:00:00"
                    && mac != localP2pMac) {
                    localP2pMac = mac
                    Timber.d("从 GroupInfo 获取 GO MAC: $mac")
                    mainHandler.post { listener?.onP2pMacReady(mac) }
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "requestGroupInfo 获取 MAC 失败")
        }
    }

    private fun requestConnectionInfo() {
        if (wifiP2pManager == null || channel == null) return

        wifiP2pManager.requestConnectionInfo(channel!!) { info: WifiP2pInfo ->
            val groupFormed = info.groupFormed
            val isGo = info.isGroupOwner
            goIpAddress = info.groupOwnerAddress?.hostAddress ?: GO_IP
            Timber.d("Wi-Fi Direct 连接信息: groupFormed=$groupFormed, isGo=$isGo, goIp=$goIpAddress")

            if (groupFormed) {
                // Wi-Fi Direct 连接后直接通知，TCP 验证由 AudioSocketBridge 负责
                mainHandler.post { listener?.onConnected() }
            }
        }
    }

    /** Member: TCP 验证连接对象是否为 Cyclink Leader */
    private fun verifyThenNotify() {
        Thread {
            val ok = tcpVerify()
            mainHandler.post {
                if (ok) {
                    Timber.d("TCP 验证通过！")
                    listener?.onConnected()
                } else {
                    Timber.d("TCP 验证失败，尝试下一个设备")
                    verifyFailedTryNext()
                }
            }
        }.start()
    }

    /**
     * 获取 Group Owner IP 地址
     */
    fun getGoIpAddress(): String = goIpAddress

    /**
     * 获取本机 Wi-Fi 网卡 MAC 地址
     */
    fun getLocalP2pMac(): String? {
        if (localP2pMac != null) return localP2pMac
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val mac = iface.hardwareAddress
                if (mac != null && mac.size == 6) {
                    val macStr = mac.joinToString(":") { "%02x".format(it) }
                    Timber.d("网卡 ${iface.name}: MAC=$macStr")
                    // 排除全零、广播、随机占位 MAC
                    if (macStr != "02:00:00:00:00:00"
                        && macStr != "00:00:00:00:00:00"
                        && !macStr.startsWith("02:00:00")
                    ) {
                        Timber.d("找到 Wi-Fi MAC: $macStr (${iface.name})")
                        localP2pMac = macStr
                        return macStr
                    }
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "读取网络接口 MAC 失败")
        }
        Timber.w("未找到有效 Wi-Fi MAC（遍历完所有网卡）")
        return null
    }

    /**
     * Member: 使用已知 MAC 直接连接 Leader（绕过 discoverPeers）
     */
    fun connectDirect(macAddress: String) {
        if (wifiP2pManager == null || channel == null) {
            listener?.onError("Wi-Fi Direct 不可用")
            return
        }
        try {
            val mac = MacAddress.fromString(macAddress)
            val config = WifiP2pConfig.Builder()
                .setDeviceAddress(mac)
                .build()
            Timber.d("Wi-Fi Direct 直连: $macAddress")
            wifiP2pManager.connect(channel!!, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Timber.d("Wi-Fi Direct 直连请求已发送")
                }
                override fun onFailure(reason: Int) {
                    val reasonStr = when (reason) {
                        WifiP2pManager.BUSY -> "BUSY"
                        else -> "ERROR($reason)"
                    }
                    Timber.e("Wi-Fi Direct 直连失败: $reasonStr")
                    mainHandler.postDelayed({ connectDirect(macAddress) }, 3000L)
                }
            })
        } catch (e: Exception) {
            Timber.e(e, "Wi-Fi Direct 直连异常")
            listener?.onError("直连失败: ${e.message}")
        }
    }

    /**
     * 是否 Group Owner
     */
    fun isGroupOwner(): Boolean = isGroupOwner

    /**
     * Wi-Fi Direct 是否已连接
     */
    fun isP2pConnected(): Boolean = connectedCount.get() > 0

    /**
     * 判断两个 MAC 地址是否匹配（精确匹配或最后 1 字节差 1，适应 BT/Wi-Fi MAC 偏移）
     */
    private fun macAddressesMatch(mac1: String, mac2: String): Boolean {
        if (mac1.equals(mac2, ignoreCase = true)) return true
        // 尝试去掉冒号后比较原始字节
        try {
            val bytes1 = mac1.replace(":", "").chunked(2).map { it.toInt(16).toByte() }
            val bytes2 = mac2.replace(":", "").chunked(2).map { it.toInt(16).toByte() }
            if (bytes1.size != 6 || bytes2.size != 6) return false
            // 检查前 5 字节是否相同（只差最后一字节）
            for (i in 0..4) {
                if (bytes1[i] != bytes2[i]) return false
            }
            return true
        } catch (e: Exception) {
            return false
        }
    }

    /**
     * 停止并清理
     */
    fun stop() {
        try {
            context.unregisterReceiver(receiver)
        } catch (e: Exception) {
            Timber.e(e, "注销 Wi-Fi Direct Receiver 失败")
        }

        if (wifiP2pManager != null && channel != null) {
            if (isGroupOwner) {
                wifiP2pManager.removeGroup(channel, null)
            }
        }
        isGroupOwner = false
        connectedCount.set(0)
        isDiscoveringOrConnecting = false
        isInitialized = false
        Timber.d("Wi-Fi Direct 已停止")
    }
}
