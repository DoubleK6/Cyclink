package com.cyclink.app.mesh

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.net.wifi.aware.PeerHandle
import com.cyclink.app.bluetooth.LeAudioManager
import com.cyclink.app.trans.AudioSocketBridge
import com.cyclink.app.trans.WifiDirectManager
import timber.log.Timber
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Mesh 网络管理器 - 统一管理设备发现和音频传输通道
 *
 * 完整流程:
 * 1. BLE / Wi-Fi Aware 发现队友
 * 2. Wi-Fi Direct P2P 建立连接
 * 3. TCP Socket 建立音频传输通道
 * 4. 启动音频管线 → 双向语音通话
 */
class MeshManager(private val context: Context) {

    private val wifiAwareManager = WifiAwareManager(context)
    private val bleDiscoveryManager = BleDiscoveryManager(context)
    private val leAudioManager = LeAudioManager(context)
    private val wifiDirectManager = WifiDirectManager(context)
    private val audioSocketBridge = AudioSocketBridge()
    private val routingTable = RoutingTable()

    private var useNan = true
    private var currentPin: String = ""
    private var isLeader = false
    private var listener: MeshListener? = null
    private var wifiDirectStarted = false
    /** Leader 选举期间：BLE 扫到同 PIN 设备时回调 MAC，不触发 Wi-Fi Direct */
    private var electionCallback: ((String) -> Unit)? = null
    private var electionPin: String = ""

    /** 已发现的 peer: peerHandle -> peerInfo */
    private val discoveredPeers = ConcurrentHashMap<PeerHandle, PeerInfo>()

    /** BLE 发现的设备地址集合（PeerHandle 不存在，直接用 BT 地址追踪） */
    private val blePeerAddresses = ConcurrentHashMap<String, PeerInfo>()

    /** GO 端: 已连接的 Member bridge 映射 (memberId → AudioSocketBridge) */
    private val memberBridges = ConcurrentHashMap<String, com.cyclink.app.trans.AudioSocketBridge>()

    data class PeerInfo(
        val peerHandle: PeerHandle? = null,
        val pin: String,
        val btAddress: String? = null,
        val verified: Boolean = false,
        val leAudioConnected: Boolean = false
    )

    interface MeshListener {
        /** 发现新设备 (Wi-Fi Aware) */
        fun onPeerDiscovered(peerHandle: PeerHandle, pin: String)
        /** 设备已验证 + 蓝牙地址已知 (Wi-Fi Aware) */
        fun onPeerReady(peerHandle: PeerHandle, btAddress: String)
        /** BLE 降级发现设备（直接获得蓝牙地址） */
        fun onBlePeerDiscovered(deviceAddress: String, pin: String)
        /** LE Audio 连接已建立 */
        fun onLeAudioConnected(peerHandle: PeerHandle, device: BluetoothDevice)
        /** 收到消息 */
        fun onMessageReceived(peerHandle: PeerHandle, data: ByteArray)
        /** 设备断开 */
        fun onPeerLost(peerHandle: PeerHandle)
        /** Wi-Fi Direct 已就绪，可启动 Socket */
        fun onWifiDirectReady()
        /** Wi-Fi Direct 错误 */
        fun onWifiDirectError(error: String)
        /** 错误 */
        fun onError(error: String)
    }

    init {
        setupWifiAwareListener()
        setupBleListener()
        setupLeAudioListener()
        setupWifiDirectListener()
        leAudioManager.init()
        wifiDirectManager.init()
        // 延迟获取 P2P MAC（等 Wi-Fi Direct 框架就绪）
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            wifiDirectManager.requestMacOnInit()
        }, 1500L)
    }

    fun setListener(listener: MeshListener?) {
        this.listener = listener
    }

    fun isWifiAwareAvailable(): Boolean = wifiAwareManager.isAvailable()
    fun isLeAudioReady(): Boolean = leAudioManager.isReady()

    fun startAsLeader(pin: String, knownP2pMac: String? = null) {
        currentPin = pin
        isLeader = true
        useNan = false

        // 确保 Wi-Fi Direct 已初始化（stop() 后重新 init 会重新注册 Receiver）
        wifiDirectManager.init()

        // Leader: BLE 广播（PIN 验证 + P2P MAC）+ Wi-Fi Direct createGroup
        // 优先级: 1) 调用方传入的已知 MAC  2) 文件持久化的 MAC  3) 纯 PIN 广播
        val effectiveMac = if (!knownP2pMac.isNullOrEmpty() && knownP2pMac != "02:00:00:00:00:00") {
            knownP2pMac  // 晋升场景：Member 阶段 TCP 握手返回的 MAC
        } else {
            getSavedP2pMac()  // 首次启动 GO：从文件加载上次持久化的 MAC
        }
        val macBytes = if (!effectiveMac.isNullOrEmpty() && effectiveMac != "02:00:00:00:00:00") {
            try {
                Timber.w("Leader: BLE 广播含 P2P MAC: $effectiveMac (来源=${if (knownP2pMac == effectiveMac) "knownP2pMac" else "文件"})")
                macToBytes(effectiveMac)
            } catch (e: Exception) {
                Timber.w(e, "P2P MAC 格式无效: $effectiveMac, 仅广播 PIN")
                ByteArray(0)
            }
        } else {
            Timber.w("Leader: BLE 广播仅 PIN (无已知 MAC，无持久化 MAC)")
            ByteArray(0)
        }
        try {
            bleDiscoveryManager.startAdvertising(pin, macBytes)
        } catch (e: Exception) {
            Timber.e(e, "BLE 广播失败")
        }
        // 延迟启动 Wi-Fi Direct，等 BLE 稳定
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            Timber.d("Leader: 创建 Wi-Fi Direct Group")
            wifiDirectManager.createGroupWithRetry()
            // 多个时间点尝试获取 P2P MAC 并更新 BLE 广播（兜底重试）
            for (delayMs in listOf(2000L, 4000L, 6000L)) {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (isLeader) {
                        wifiDirectManager.requestGroupInfoForMacWithRetry()
                    }
                }, delayMs)
            }
        }, 800L)
    }

    fun joinAsMember(pin: String) {
        currentPin = pin
        isLeader = false
        useNan = false
        // 重置上次连接残留的 wifiDirectStarted，确保本次 BLE 扫描能正常触发 triggerWifiDirect
        // 注意: 不重置 preferredMac — 外部可能已通过选举扫描设置了目标 MAC
        wifiDirectStarted = false
        // 确保 Wi-Fi Direct 已初始化（stop() 后重新 init 会重新注册 Receiver）
        wifiDirectManager.init()
        // Member: BLE 扫描（发现 Leader 的广播），然后 Wi-Fi Direct 连接
        try {
            bleDiscoveryManager.startScanning(pin)
        } catch (e: Exception) {
            Timber.e(e, "BLE 扫描失败")
        }
    }

    fun getVerifiedPeerCount(): Int =
        discoveredPeers.values.count { it.verified } + blePeerAddresses.values.count { it.verified }

    fun getLeAudioConnectedPeers(): List<PeerInfo> =
        discoveredPeers.values.filter { it.leAudioConnected } +
        blePeerAddresses.values.filter { it.leAudioConnected }

    fun getDiscoveredPeers(): List<PeerInfo> =
        discoveredPeers.values.toList() + blePeerAddresses.values.toList()

    fun stop() {
        // 先停所有 member bridge，再停服务端 bridge（关闭 ServerSocket）
        memberBridges.values.forEach { it.stop() }
        memberBridges.clear()
        audioSocketBridge.stop()
        wifiDirectManager.stop()
        leAudioManager.disconnect()
        wifiAwareManager.stop()
        bleDiscoveryManager.stop()
        discoveredPeers.clear()
        blePeerAddresses.clear()
        routingTable.clear()
        wifiDirectStarted = false
        wifiDirectManager.preferredMac = null
        electionCallback = null
        electionPin = ""
    }

    /**
     * Leader 选举扫描: BLE 扫描同 PIN 的广播，发现后回调，不触发 Wi-Fi Direct 连接。
     * 用于 GO 掉线后 Member 互发现 + 新 GO 冲突检测。
     */
    fun startElectionScan(pin: String, onFound: (goMac: String) -> Unit) {
        electionPin = pin
        electionCallback = onFound
        try {
            bleDiscoveryManager.startScanning(pin)
            Timber.d("选举 BLE 扫描已启动: PIN=$pin")
        } catch (e: Exception) {
            Timber.e(e, "选举 BLE 扫描失败")
        }
    }

    fun stopElectionScan() {
        electionCallback = null
        electionPin = ""
        try {
            bleDiscoveryManager.stop()
        } catch (e: Exception) {
            Timber.e(e, "停止选举 BLE 扫描失败")
        }
    }

    fun getRoutingTable(): RoutingTable = routingTable
    fun getLeAudioManager(): LeAudioManager = leAudioManager
    fun getAudioSocketBridge(): AudioSocketBridge = audioSocketBridge
    fun getWifiDirectManager(): WifiDirectManager = wifiDirectManager
    fun getMemberBridges(): ConcurrentHashMap<String, com.cyclink.app.trans.AudioSocketBridge> = memberBridges

    // ==================== 内部方法 ====================

    private fun setupWifiAwareListener() {
        wifiAwareManager.setListener(object : WifiAwareManager.WifiAwareListener {
            override fun onPeerDiscovered(peerHandle: PeerHandle, pin: String) {
                // Wi-Fi Aware 已通过服务名过滤，Member 端已验证 PIN
                // Leader 端收到的 PIN 可能为空（订阅者的 serviceSpecificInfo 不包含 PIN）
                discoveredPeers[peerHandle] = PeerInfo(peerHandle, pin, verified = true)
                listener?.onPeerDiscovered(peerHandle, pin)
            }

            override fun onPeerBtAddress(peerHandle: PeerHandle, btAddress: String) {
                Timber.d("收到蓝牙地址: $btAddress")
                val existing = discoveredPeers[peerHandle]
                if (existing != null) {
                    discoveredPeers[peerHandle] = existing.copy(
                        btAddress = btAddress,
                        verified = true
                    )
                } else {
                    // 消息乱序到达: BT 地址比 onPeerDiscovered 先到
                    // 直接创建条目，PIN 使用 currentPin
                    Timber.d("首次收到该 peer 的 BT 地址，创建条目")
                    discoveredPeers[peerHandle] = PeerInfo(
                        peerHandle, currentPin, btAddress, verified = true
                    )
                    listener?.onPeerDiscovered(peerHandle, currentPin)
                }
                listener?.onPeerReady(peerHandle, btAddress)
                // 自动建立 LE Audio 连接
                connectLeAudio(peerHandle, btAddress)
            }

            override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray, messageId: Int) {
                listener?.onMessageReceived(peerHandle, message)
            }

            override fun onPeerLost(peerHandle: PeerHandle) {
                discoveredPeers.remove(peerHandle)
                routingTable.removeNode(peerHandle.hashCode().toString())
                listener?.onPeerLost(peerHandle)
            }

            override fun onError(error: String) {
                listener?.onError(error)
            }
        })
    }

    private fun setupBleListener() {
        bleDiscoveryManager.setListener(object : BleDiscoveryManager.BleDiscoveryListener {
            override fun onPeerDiscovered(deviceAddress: String, pin: String, wifiP2pMac: String?) {
                Timber.d("BLE 发现设备: $deviceAddress, PIN=$pin, wifiMac=$wifiP2pMac")

                // 选举扫描模式：只检测同 PIN 的广播，不连 Wi-Fi Direct
                if (electionCallback != null && pin == electionPin) {
                    val goMac = wifiP2pMac ?: "unknown"
                    Timber.d("选举扫描命中: $deviceAddress (GO_MAC=$goMac)")
                    electionCallback?.invoke(goMac)
                    return
                }

                blePeerAddresses[deviceAddress] = PeerInfo(
                    peerHandle = null,
                    pin = pin,
                    btAddress = deviceAddress,
                    verified = true
                )
                listener?.onBlePeerDiscovered(deviceAddress, pin)
                // 启动 Wi-Fi Direct: 优先使用直连 MAC
                triggerWifiDirect(wifiP2pMac)
                connectLeAudio(deviceAddress)
            }
            override fun onError(error: String) {
                listener?.onError(error)
            }
        })
    }

    private fun setupLeAudioListener() {
        leAudioManager.setListener(object : LeAudioManager.LeAudioListener {
            override fun onProfileReady() {
                Timber.d("LE Audio Profile 就绪")
            }

            override fun onDeviceConnected(device: BluetoothDevice) {
                Timber.d("LE Audio 设备已连接: ${device.address}")
                // 先查 NAN 发现的 peer
                val nanPeer = discoveredPeers.values.find { it.btAddress == device.address }
                if (nanPeer != null && nanPeer.peerHandle != null) {
                    discoveredPeers[nanPeer.peerHandle] = nanPeer.copy(leAudioConnected = true)
                    listener?.onLeAudioConnected(nanPeer.peerHandle, device)
                    return
                }
                // 再查 BLE 发现的 peer
                val blePeer = blePeerAddresses[device.address]
                if (blePeer != null) {
                    blePeerAddresses[device.address] = blePeer.copy(leAudioConnected = true)
                    // BLE peer 没有 PeerHandle，传 null（GroupManager 需能处理）
                }
            }

            override fun onDeviceDisconnected(device: BluetoothDevice) {
                Timber.d("LE Audio 设备已断开: ${device.address}")
                val nanPeer = discoveredPeers.values.find { it.btAddress == device.address }
                if (nanPeer != null && nanPeer.peerHandle != null) {
                    discoveredPeers[nanPeer.peerHandle] = nanPeer.copy(leAudioConnected = false)
                }
                blePeerAddresses[device.address]?.let {
                    blePeerAddresses[device.address] = it.copy(leAudioConnected = false)
                }
            }

            override fun onBroadcastFound(broadcastId: Int, name: String?) {}
            override fun onError(error: String) {
                listener?.onError(error)
            }
        })
    }

    private fun connectLeAudio(peerHandle: PeerHandle, btAddress: String) {
        if (leAudioManager.isReady()) {
            Timber.d("发起 LE Audio 连接: $btAddress")
            leAudioManager.connectToDevice(btAddress)
        } else {
            Timber.w("LE Audio 未就绪，延迟连接")
        }
    }

    /** BLE 路径的 LE Audio 连接（不需要 PeerHandle） */
    private fun connectLeAudio(btAddress: String) {
        if (leAudioManager.isReady()) {
            Timber.d("发起 LE Audio 连接 (BLE): $btAddress")
            leAudioManager.connectToDevice(btAddress)
        } else {
            Timber.w("LE Audio 未就绪，延迟连接")
        }
    }

    private fun setupWifiDirectListener() {
        wifiDirectManager.setListener(object : WifiDirectManager.WifiDirectListener {
            override fun onWifiP2pEnabled(enabled: Boolean) {
                Timber.d("Wi-Fi Direct: ${if (enabled) "已启用" else "已禁用"}")
            }

            override fun onGroupCreated() {
                Timber.d("Wi-Fi Direct: Group 已创建，等待 Member 连接...")
                // Leader 建组后启动 TCP Server
                listener?.onWifiDirectReady()
            }

            override fun onP2pMacReady(mac: String) {
                Timber.w("P2P MAC 就绪: $mac, 正在更新 BLE 广播...")
                // 持久化 P2P MAC 到文件，下次启动可用
                saveP2pMac(mac)
                if (isLeader) {
                    // Leader 将真实 P2P MAC 写入 BLE 广播，供后续 Member 直连
                    val macBytes = mac.split(":").map { it.toInt(16).toByte() }.toByteArray()
                    if (macBytes.size == 6) {
                        bleDiscoveryManager.updateAdvertisingWithMac(macBytes)
                        Timber.w("BLE 广播已更新: 包含 P2P MAC $mac")
                    }
                }
            }

            override fun onConnected() {
                Timber.d("Wi-Fi Direct: 已连接")
                // Member 连接后启动 TCP Client
                if (!isLeader) {
                    listener?.onWifiDirectReady()
                }
            }

            override fun onDisconnected() {
                Timber.d("Wi-Fi Direct: 已断开")
            }

            override fun onError(error: String) {
                Timber.e("Wi-Fi Direct 错误: $error")
                listener?.onWifiDirectError(error)
            }
        })
    }

    /**
     * 触发 Wi-Fi Direct 连接。
     * 统一走 discoverPeers 遍历路径（connectDirect 在某些设备上不可用）。
     * 如果 BLE 扫描拿到了 GO P2P MAC，写入 preferredMac 让 discoverPeers 优先尝试。
     * 如果没拿到，等 4 秒再开始给 GO 留窗口期。
     */
    private fun triggerWifiDirect(wifiP2pMac: String?) {
        if (wifiDirectStarted) {
            Timber.d("triggerWifiDirect 跳过: wifiDirectStarted 已为 true, wifiP2pMac=$wifiP2pMac")
            return
        }
        wifiDirectStarted = true

        val realMac = if (wifiP2pMac != null && wifiP2pMac != "02:00:00:00:00:00") wifiP2pMac else null

        if (realMac != null) {
            // 有 MAC，设置优先 MAC 后走 discoverPeers
            Timber.d("BLE 拿到 GO MAC: $realMac，设置 preferredMac 后走 discoverPeers")
            wifiDirectManager.preferredMac = realMac
            Timber.d("preferredMac 已设置: ${wifiDirectManager.preferredMac}")
            doDiscoverPeers()
        } else {
            // 没 MAC，等 4 秒给 GO 更新广播的窗口期
            Timber.d("BLE 未拿到 GO MAC (wifiP2pMac=$wifiP2pMac)，等待 4s...")
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            handler.postDelayed({
                doDiscoverPeers()
            }, 4000L)
        }
    }

    private fun doDiscoverPeers() {
        bleDiscoveryManager.stop()
        Timber.d("Member: discoverPeers + TCP 验证 (PIN: $currentPin)")
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            wifiDirectManager.startDiscovery(currentPin)
        }, 800L)
    }

    /** MAC 字符串 "aa:bb:cc:dd:ee:ff" → 6 字节 raw bytes */
    private fun macToBytes(mac: String): ByteArray {
        return mac.split(":").map { it.toInt(16).toByte() }.toByteArray()
    }

    // ==================== 配置持久化 ====================

    /** 持久化 P2P MAC 到 JSON 配置文件（内部存储，无需额外权限） */
    private fun saveP2pMac(mac: String) {
        try {
            val file = File(context.filesDir, CONFIG_FILE_NAME)
            // 保留已有配置项，更新 p2p_mac
            val json = if (file.exists()) {
                try { JSONObject(file.readText()) } catch (_: Exception) { JSONObject() }
            } else {
                JSONObject()
            }
            json.put("p2p_mac", mac)
            file.writeText(json.toString(2))
            Timber.d("P2P MAC 已保存: $mac")
        } catch (e: Exception) {
            Timber.e(e, "P2P MAC 保存失败")
        }
    }

    /** 从 JSON 配置文件读取持久化的 P2P MAC，文件不存在或字段无效则返回 null */
    private fun getSavedP2pMac(): String? {
        try {
            val file = File(context.filesDir, CONFIG_FILE_NAME)
            if (!file.exists()) return null
            val json = JSONObject(file.readText())
            val mac = json.optString("p2p_mac", "").trim()
            if (mac.isEmpty() || mac == "02:00:00:00:00:00") return null
            // 基本格式校验: aa:bb:cc:dd:ee:ff (17 个字符)
            if (mac.length != 17 || mac.count { it == ':' } != 5) return null
            Timber.d("从配置文件读取 P2P MAC: $mac")
            return mac
        } catch (e: Exception) {
            Timber.e(e, "配置读取失败")
            return null
        }
    }

    companion object {
        private const val CONFIG_FILE_NAME = "cyclink_config.json"
    }
}