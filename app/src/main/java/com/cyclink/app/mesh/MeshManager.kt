package com.cyclink.app.mesh

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.net.wifi.aware.PeerHandle
import com.cyclink.app.bluetooth.LeAudioManager
import com.cyclink.app.trans.AudioSocketBridge
import com.cyclink.app.trans.WifiDirectManager
import timber.log.Timber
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
    }

    fun setListener(listener: MeshListener?) {
        this.listener = listener
    }

    fun isWifiAwareAvailable(): Boolean = wifiAwareManager.isAvailable()
    fun isLeAudioReady(): Boolean = leAudioManager.isReady()

    fun startAsLeader(pin: String) {
        currentPin = pin
        isLeader = true
        useNan = false

        // Leader: BLE 广播（PIN 验证）+ Wi-Fi Direct createGroup
        try {
            bleDiscoveryManager.startAdvertising(pin)
        } catch (e: Exception) {
            Timber.e(e, "BLE 广播失败")
        }
        // 延迟启动 Wi-Fi Direct，等 BLE 稳定
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            Timber.d("Leader: 创建 Wi-Fi Direct Group")
            wifiDirectManager.createGroupWithRetry()
        }, 800L)
    }

    fun joinAsMember(pin: String) {
        currentPin = pin
        isLeader = false
        useNan = false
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
        audioSocketBridge.stop()
        wifiDirectManager.stop()
        leAudioManager.disconnect()
        wifiAwareManager.stop()
        bleDiscoveryManager.stop()
        discoveredPeers.clear()
        blePeerAddresses.clear()
        memberBridges.clear()
        routingTable.clear()
        wifiDirectStarted = false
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
                Timber.d("Wi-Fi Direct: 本机 P2P MAC 就绪: $mac")
                if (isLeader) {
                    // Leader 将真实 P2P MAC 写入 BLE 广播，供后续 Member 直连
                    val macBytes = mac.split(":").map { it.toInt(16).toByte() }.toByteArray()
                    if (macBytes.size == 6) {
                        bleDiscoveryManager.updateAdvertisingWithMac(macBytes)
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

    private fun triggerWifiDirect(wifiP2pMac: String?) {
        if (wifiDirectStarted) return
        wifiDirectStarted = true

        bleDiscoveryManager.stop()
        Timber.d("Member: 已停止 BLE 扫描")

        // 过滤 Android 隐私占位 MAC (02:00:00:00:00:00)
        val realMac = if (wifiP2pMac != null && wifiP2pMac != "02:00:00:00:00:00") wifiP2pMac else null

        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (realMac != null) {
                Timber.d("Member: 直连 Leader: $realMac")
                wifiDirectManager.connectDirect(realMac)
            } else {
                // discoverPeers + 逐设备 TCP 验证
                Timber.d("Member: discoverPeers + TCP 验证 (PIN: $currentPin)")
                wifiDirectManager.startDiscovery(currentPin)
            }
        }, 800L)
    }

    /** MAC 字符串 "aa:bb:cc:dd:ee:ff" → 6 字节 raw bytes */
    private fun macToBytes(mac: String): ByteArray {
        return mac.split(":").map { it.toInt(16).toByte() }.toByteArray()
    }
}