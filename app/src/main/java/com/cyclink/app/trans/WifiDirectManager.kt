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
    /** Member 端: 本次发现到的 GO 的 P2P MAC，供 TCP 握手时使用 */
    @Volatile var discoveredGoMac: String? = null
    /** BLE 扫描拿到的 GO MAC，discoverPeers 时优先尝试这个设备 */
    @Volatile var preferredMac: String? = null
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
                        Timber.d("Wi-Fi Direct 已断开 (isGO=$isGroupOwner)")
                        // GO 端: 忽略 Wi-Fi Direct 层断开广播
                        // 多设备加入 Group 时系统会短暂报告 isConnected=false (重协商瞬态)，
                        // 然后立即恢复。Member 的真正连接状态由 TCP 心跳单独跟踪，不应
                        // 被 Wi-Fi Direct 层的瞬态广播干扰。
                        if (isGroupOwner) return
                        connectedCount.set(0)
                        mainHandler.post { listener?.onDisconnected() }
                        // Member 逐个试设备: 连到非 GO 设备后被断开，继续试下一个
                        if (pendingDevices.isNotEmpty() && pendingIndex < pendingDevices.size) {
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
                    if (newMac != null && newMac != "02:00:00:00:00:00") {
                        if (newMac != localP2pMac) {
                            localP2pMac = newMac
                            Timber.w("P2P MAC 获取成功 [WIFI_P2P_THIS_DEVICE]: $localP2pMac")
                            mainHandler.post { listener?.onP2pMacReady(newMac) }
                        }
                    } else {
                        Timber.w("P2P MAC 获取失败 [WIFI_P2P_THIS_DEVICE]: ${if (newMac == null) "MAC为null" else "占位符 $newMac"}")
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
     * 初始化阶段主动获取 P2P MAC。
     * 在 init() 注册 Receiver 后延迟调用，等 WIFI_P2P_THIS_DEVICE_CHANGED 广播有机会到达。
     * 同时用 NetworkInterface 作为兜底。
     */
    fun requestMacOnInit() {
        // 路径 1: NetworkInterface 遍历（不需要 Group 已创建）
        val ifaceMac = getLocalP2pMac()
        if (ifaceMac != null) {
            Timber.w("P2P MAC 初始化获取 [NetworkInterface]: $ifaceMac")
            if (localP2pMac == null || localP2pMac == "02:00:00:00:00:00") {
                localP2pMac = ifaceMac
                mainHandler.post { listener?.onP2pMacReady(ifaceMac) }
            }
        } else {
            Timber.w("P2P MAC 初始化获取 [NetworkInterface]: 未找到有效 MAC")
        }

        // 路径 2: WIFI_P2P_THIS_DEVICE_CHANGED 广播（如果还没到，后续到达时会自动处理并打日志）
        if (localP2pMac != null && localP2pMac != "02:00:00:00:00:00") {
            Timber.w("P2P MAC 初始化完成: 最终 MAC = $localP2pMac")
        } else {
            Timber.w("P2P MAC 初始化未完成: 等待 WIFI_P2P_THIS_DEVICE_CHANGED 广播...")
        }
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
        if (wifiP2pManager == null || channel == null) {
            Timber.e("Wi-Fi Direct 不可用，无法创建 Group")
            listener?.onError("Wi-Fi Direct 不可用")
            return
        }

        val attempt = retryCount + 1
        if (retryCount > 0) {
            Timber.d("Wi-Fi Direct Group 创建重试 $attempt")
        } else {
            Timber.d("Wi-Fi Direct Group 创建尝试 1")
        }

        wifiP2pManager.createGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                isGroupOwner = true
                Timber.d("Wi-Fi Direct Group 创建成功${if (retryCount > 0) " (第${attempt}次尝试)" else ""}")
                mainHandler.post {
                    listener?.onGroupCreated()
                    requestGroupInfoForMac()
                }
            }
            override fun onFailure(reason: Int) {
                val reasonStr = when (reason) {
                    WifiP2pManager.BUSY -> "BUSY"
                    WifiP2pManager.ERROR -> "ERROR"
                    else -> "reason=$reason"
                }
                Timber.w("Wi-Fi Direct 创建失败 ($reasonStr)，3s 后重试 (第${attempt}次)")
                wifiP2pManager?.cancelConnect(channel, null)
                mainHandler.postDelayed(
                    { createGroupWithRetry(retryCount + 1) },
                    3000L
                )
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
    /** TCP 验证失败的设备 MAC，本轮不再重试 */
    private val failedMacs = mutableSetOf<String>()

    private fun requestPeers() {
        if (wifiP2pManager == null || channel == null) return
        if (connectedCount.get() > 0 || isGroupOwner) return
        if (isDiscoveringOrConnecting) return
        isDiscoveringOrConnecting = true

        wifiP2pManager.requestPeers(channel!!) { peers: WifiP2pDeviceList? ->
            val deviceList = peers?.deviceList ?: emptyList()
            val currentPreferredMac = preferredMac
            Timber.d("发现 ${deviceList.size} 个 Wi-Fi Direct 设备, preferredMac=$currentPreferredMac")

            // 过滤: 排除占位 MAC 和打印机。如果已知 GO MAC，只保留匹配的设备
            val available = deviceList.filter {
                val isPlaceholderMac = it.deviceAddress == "00:00:00:00:00:00"
                        || it.deviceAddress == "02:00:00:00:00:00"
                val isValid = (it.status == WifiP2pDevice.AVAILABLE || it.status == WifiP2pDevice.INVITED)
                        && !isPlaceholderMac
                        && it.deviceName.isNotBlank()
                if (!isValid) {
                    Timber.d("  过滤无效: ${it.deviceName} (${it.deviceAddress}) status=${it.status}")
                    return@filter false
                }
                // 已知 GO MAC 时只保留匹配设备
                if (currentPreferredMac != null) {
                    val matches = it.deviceAddress.equals(currentPreferredMac, ignoreCase = true)
                    if (!matches) {
                        Timber.d("  过滤非目标: ${it.deviceName} (${it.deviceAddress}) != $currentPreferredMac")
                    }
                    return@filter matches
                }
                true
            }.sortedBy {
                when {
                    it.deviceName.startsWith("DIRECT-") || it.deviceName.startsWith("EPSON") -> 1
                    else -> 0
                }
            }

            for (d in available) {
                Timber.d("  -> ${d.deviceName} (${d.deviceAddress})")
            }

            if (available.isNotEmpty()) {
                pendingDevices.clear()
                pendingDevices.addAll(available)
                pendingIndex = 0
                failedMacs.clear()
                tryNextDevice()
            } else {
                Timber.d("无可连接设备，重新发现")
                isDiscoveringOrConnecting = false
                mainHandler.postDelayed({ discoverPeersWithRetry(0) }, DISCOVERY_RETRY_MS)
            }
        }
    }

    /** 逐个尝试设备，跳过本轮已验证失败的 MAC */
    private fun tryNextDevice() {
        while (pendingIndex < pendingDevices.size) {
            val device = pendingDevices[pendingIndex]
            pendingIndex++
            if (device.deviceAddress in failedMacs) {
                Timber.d("跳过已验证失败的设备: ${device.deviceName} (${device.deviceAddress})")
                continue
            }
            Timber.d("尝试 Wi-Fi Direct 连接 [${pendingIndex}/${pendingDevices.size}]: ${device.deviceName} (${device.deviceAddress})")
            connectToDevice(device)
            return
        }
        Timber.d("所有设备已尝试，重新发现")
        pendingDevices.clear()
        failedMacs.clear()
        isDiscoveringOrConnecting = false
        mainHandler.postDelayed({ discoverPeersWithRetry(0) }, DISCOVERY_RETRY_MS)
    }

    /** 当前连接的设备 TCP 验证失败，记录并尝试下一个 */
    fun verifyFailedTryNext() {
        // 记录本次连接的设备 MAC，后续 tryNextDevice 会跳过它
        if (pendingIndex > 0 && pendingIndex <= pendingDevices.size) {
            val failedMac = pendingDevices[pendingIndex - 1].deviceAddress
            failedMacs.add(failedMac)
            Timber.d("验证失败，加入黑名单: $failedMac")
        }
        Timber.d("断开当前连接，尝试下一个设备")
        if (wifiP2pManager != null && channel != null) {
            wifiP2pManager.removeGroup(channel, null)
        }
        // removeGroup 后 WIFI_P2P_CONNECTION_CHANGED_ACTION 断开分支会调用 tryNextDevice()
        // 不需要在这里启动新的发现流程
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

    private fun connectToDevice(device: WifiP2pDevice, busyRetry: Int = 0) {
        if (wifiP2pManager == null || channel == null) return

        discoveredGoMac = device.deviceAddress
        val mac = MacAddress.fromString(device.deviceAddress)
        val config = WifiP2pConfig.Builder()
            .setDeviceAddress(mac)
            .build()

        wifiP2pManager.connect(channel!!, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Timber.d("Wi-Fi Direct 连接请求已发送: ${device.deviceName}")
            }
            override fun onFailure(reason: Int) {
                if (reason == 2 && busyRetry < 3) {
                    // BUSY 是瞬态，重试同一设备
                    Timber.w("Wi-Fi Direct BUSY, ${busyRetry + 1}/3 次后重试: ${device.deviceName}")
                    mainHandler.postDelayed({ connectToDevice(device, busyRetry + 1) }, 2000L)
                } else {
                    Timber.e("Wi-Fi Direct 连接失败: reason=$reason (${device.deviceName}), 尝试下一个")
                    mainHandler.postDelayed({ tryNextDevice() }, 500L)
                }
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
                val goDevice = group?.owner
                val mac = goDevice?.deviceAddress
                if (mac != null && mac != "02:00:00:00:00:00") {
                    if (mac != localP2pMac) {
                        localP2pMac = mac
                        Timber.w("P2P MAC 获取成功 [GroupInfo]: $mac")
                        mainHandler.post { listener?.onP2pMacReady(mac) }
                    }
                } else {
                    Timber.w("P2P MAC 获取失败 [GroupInfo]: ${if (mac == null) "owner信息为空" else "占位符 $mac"}")
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "P2P MAC 获取失败 [GroupInfo异常]")
        }
    }

    /**
     * 带重试的 requestGroupInfoForMac
     * startAsLeader 时多个时间点调用，确保 BLE 广播一定能拿到 MAC
     */
    fun requestGroupInfoForMacWithRetry(retryCount: Int = 0) {
        if (wifiP2pManager == null || channel == null || !isGroupOwner) {
            Timber.w("P2P MAC 获取跳过: manager/channel 为空 或 非 GO")
            return
        }
        if (localP2pMac != null && localP2pMac != "02:00:00:00:00:00") return // 已获取到有效 MAC
        try {
            wifiP2pManager.requestGroupInfo(channel!!) { group: WifiP2pGroup? ->
                val goDevice = group?.owner
                val mac = goDevice?.deviceAddress
                if (mac != null && mac != "02:00:00:00:00:00") {
                    if (mac != localP2pMac) {
                        localP2pMac = mac
                        Timber.w("P2P MAC 获取成功 [GroupInfo重试${retryCount}次]: $mac")
                        mainHandler.post { listener?.onP2pMacReady(mac) }
                    }
                } else if (retryCount < 3) {
                    Timber.d("P2P MAC 重试 ${retryCount + 1}/3: 仍为${if (mac == null) "空" else "占位符 $mac"}")
                    mainHandler.postDelayed(
                        { requestGroupInfoForMacWithRetry(retryCount + 1) },
                        2000L
                    )
                } else {
                    Timber.e("P2P MAC 获取彻底失败: 3次重试后仍无法获取有效 MAC")
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "P2P MAC 获取异常 [GroupInfo重试]")
            if (retryCount < 3) {
                mainHandler.postDelayed(
                    { requestGroupInfoForMacWithRetry(retryCount + 1) },
                    2000L
                )
            }
        }
    }

    private fun requestConnectionInfo() {
        if (wifiP2pManager == null || channel == null) return

        wifiP2pManager.requestConnectionInfo(channel!!) { info: WifiP2pInfo ->
            val groupFormed = info.groupFormed
            val isGo = info.isGroupOwner
            goIpAddress = info.groupOwnerAddress?.hostAddress ?: GO_IP
            Timber.d("Wi-Fi Direct 连接信息: groupFormed=$groupFormed, isGo=$isGo, goIp=$goIpAddress")

            if (groupFormed && !isGo) {
                // Member 侧: 查询实际 GO 的 MAC（connectToDevice 参数可能不准确）
                // BUSY 重试等场景下，实际连接的 Group 可能不是 connectToDevice 指定的设备
                try {
                    wifiP2pManager.requestGroupInfo(channel!!) { group: WifiP2pGroup? ->
                        val realGoMac = group?.owner?.deviceAddress
                        if (realGoMac != null && realGoMac != "02:00:00:00:00:00") {
                            Timber.d("从 GroupInfo 获取实际 GO MAC: $realGoMac (之前: $discoveredGoMac)")
                            discoveredGoMac = realGoMac
                        }
                        mainHandler.post { listener?.onConnected() }
                    }
                } catch (e: Exception) {
                    Timber.e(e, "查询实际 GO MAC 失败")
                    mainHandler.post { listener?.onConnected() }
                }
            } else if (groupFormed) {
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
     * Member: 使用已知 MAC 直接连接 Leader
     * 先 discoverPeers 让 P2P 子系统就绪，然后 connect 到已知 MAC。
     * connect() 在 P2P 状态机未就绪时会直接返回 ERROR(0)，必须先用 discoverPeers 暖机。
     * 最多重试 3 次，失败后降级到标准 discoverPeers 流程。
     */
    fun connectDirect(macAddress: String, retryCount: Int = 0) {
        if (wifiP2pManager == null || channel == null) {
            listener?.onError("Wi-Fi Direct 不可用")
            return
        }
        discoveredGoMac = macAddress
        // 防止 discoverPeers 触发 WIFI_P2P_PEERS_CHANGED → requestPeers() → tryNextDevice() 干扰
        isDiscoveringOrConnecting = true
        try {
            wifiP2pManager.cancelConnect(channel!!, null)
            val mac = MacAddress.fromString(macAddress)
            val config = WifiP2pConfig.Builder()
                .setDeviceAddress(mac)
                .build()

            Timber.d("Wi-Fi Direct 直连: $macAddress (先 discoverPeers 暖机)")

            // Step 1: discoverPeers 让 P2P 子系统进入就绪状态
            wifiP2pManager.discoverPeers(channel!!, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Timber.d("discoverPeers 就绪，发起 connect")
                    // Step 2: 连接到已知 MAC
                    wifiP2pManager!!.connect(channel!!, config, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            Timber.d("Wi-Fi Direct 直连请求已发送")
                            isDiscoveringOrConnecting = false
                        }
                        override fun onFailure(reason: Int) {
                            handleConnectFailure(macAddress, retryCount, reason)
                        }
                    })
                }
                override fun onFailure(reason: Int) {
                    Timber.w("discoverPeers 失败 (reason=$reason)，仍尝试直连")
                    // discoverPeers 失败了也尝试直接 connect（某些设备不需要暖机）
                    wifiP2pManager!!.connect(channel!!, config, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            Timber.d("Wi-Fi Direct 直连请求已发送（跳过 discoverPeers）")
                            isDiscoveringOrConnecting = false
                        }
                        override fun onFailure(reason2: Int) {
                            handleConnectFailure(macAddress, retryCount, reason2)
                        }
                    })
                }
            })
        } catch (e: Exception) {
            Timber.e(e, "Wi-Fi Direct 直连异常")
            handleConnectFailure(macAddress, retryCount, -1)
        }
    }

    private fun handleConnectFailure(macAddress: String, retryCount: Int, reason: Int) {
        if (reason == WifiP2pManager.BUSY && retryCount < 3) {
            Timber.w("Wi-Fi Direct 直连 BUSY, ${retryCount + 1}/3 重试")
            isDiscoveringOrConnecting = false
            mainHandler.postDelayed({ connectDirect(macAddress, retryCount + 1) }, 3000L)
        } else if (retryCount < 2) {
            Timber.w("Wi-Fi Direct 直连失败: ERROR($reason), ${retryCount + 1}/3 重试")
            isDiscoveringOrConnecting = false
            mainHandler.postDelayed({ connectDirect(macAddress, retryCount + 1) }, 3000L)
        } else {
            Timber.e("Wi-Fi Direct 直连 3 次均失败，降级到 discoverPeers 标准流程")
            isDiscoveringOrConnecting = false
            mainHandler.postDelayed({ discoverPeersWithRetry(0) }, 1000L)
        }
    }

    /**
     * 是否 Group Owner
     */
    fun isGroupOwner(): Boolean = isGroupOwner

    /** 获取 WifiP2pManager 实例（供 AudioSocketBridge 查询 GroupInfo） */
    fun getP2pManager(): WifiP2pManager? = wifiP2pManager
    /** 获取 P2P Channel（供 AudioSocketBridge 查询 GroupInfo） */
    fun getP2pChannel(): WifiP2pManager.Channel? = channel

    /**
     * 外部设置本机 P2P MAC（Member 在握手时告知 GO 的真实 MAC）
     * 设置后触发 onP2pMacReady → BLE 广播更新
     */
    fun updateLocalP2pMac(mac: String) {
        if (mac == "02:00:00:00:00:00" || mac == localP2pMac) return
        localP2pMac = mac
        Timber.w("P2P MAC 外部更新: $mac")
        mainHandler.post { listener?.onP2pMacReady(mac) }
    }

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
            // 取消可能残留的连接请求
            wifiP2pManager.cancelConnect(channel, null)
            // Member 也必须 removeGroup 彻底退出，否则底层残留再连会报 ERROR(0)
            wifiP2pManager.removeGroup(channel, null)
        }
        isGroupOwner = false
        connectedCount.set(0)
        isDiscoveringOrConnecting = false
        isInitialized = false
        discoveredGoMac = null
        Timber.d("Wi-Fi Direct 已停止")
    }
}
