package com.cyclink.app.group

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.wifi.aware.PeerHandle
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.cyclink.app.audio.AudioPipeline
import com.cyclink.app.bluetooth.LeAudioManager
import com.cyclink.app.mesh.MeshManager
import com.cyclink.app.service.CyclinkForegroundService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * 组网管理器 - 队伍创建、加入、退出、解散
 *
 * 协调 MeshManager (设备发现)、LeAudioManager (音频传输)、AudioPipeline (采集/播放)
 *
 * 完整流程:
 * 1. Wi-Fi Aware 发现队友 -> 交换蓝牙地址
 * 2. 建立 LE Audio 连接
 * 3. 启动 AudioPipeline (采集 + 播放)
 * 4. Android 音频框架自动路由音频到 LE Audio 设备
 * 5. 通话中...
 * 6. 退出/解散 -> 停止 AudioPipeline + 断开 LE Audio + 停止 Wi-Fi Aware
 */
class GroupManager(private val context: Context) {

    enum class GroupState {
        IDLE,       // 未组网
        CREATING,   // 正在创建队伍
        JOINING,    // 正在加入队伍
        CONNECTED,  // 已连接
        LEAVING     // 正在退出
    }

    enum class Role {
        LEADER,     // 领骑者/中转者
        MEMBER      // 普通队员
    }

    data class GroupInfo(
        val pin: String = "",
        val role: Role = Role.MEMBER,
        val memberCount: Int = 0,
        val networkKey: ByteArray = ByteArray(0),
        val selfMac: String = "",       // 本机 P2P MAC
        val goMac: String? = null,      // GO 的 P2P MAC (仅 Member 侧有效)
        val isStandby: Boolean = false  // 是否为 GO 指定的备用 GO
    )

    private val meshManager = MeshManager(context)
    private val leAudioManager = meshManager.getLeAudioManager()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val audioPipeline = AudioPipeline(context, audioManager)

    private val leaderElection = LeaderElection()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var isReconnecting = false

    private val _state = MutableStateFlow(GroupState.IDLE)
    val state: StateFlow<GroupState> = _state.asStateFlow()

    private val _groupInfo = MutableStateFlow(GroupInfo())
    val groupInfo: StateFlow<GroupInfo> = _groupInfo.asStateFlow()

    private val _members = MutableStateFlow<List<String>>(emptyList())
    val members: StateFlow<List<String>> = _members.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** 已记录的成员标识集合，防止 NAN 和 BLE 重复计数 */
    private val knownMemberIds = mutableSetOf<String>()

    init {
        setupMeshListener()
    }

    /**
     * 创建队伍
     * @return 生成的 6 位 PIN 码
     */
    fun createTeam(): String {
        val pin = generatePin()
        Timber.d("创建队伍: PIN=$pin")
        _error.value = null

        _state.value = GroupState.CREATING
        _groupInfo.value = GroupInfo(
            pin = pin,
            role = Role.LEADER,
            memberCount = 1
        )

        try {
            // 启动 Wi-Fi Aware 发布
            meshManager.startAsLeader(pin)
            _state.value = GroupState.CONNECTED
            startForegroundService()
        } catch (e: SecurityException) {
            Timber.e(e, "创建队伍失败: 权限不足")
            _error.value = "权限不足，请重新授权后重试"
            _state.value = GroupState.IDLE
        } catch (e: Exception) {
            Timber.e(e, "创建队伍失败")
            _error.value = "创建失败: ${e.message}"
            _state.value = GroupState.IDLE
        }

        return pin
    }

    /**
     * 加入队伍
     * @param pin 6 位 PIN 码
     */
    fun joinTeam(pin: String) {
        Timber.d("加入队伍: PIN=$pin")
        _error.value = null

        _state.value = GroupState.JOINING
        _groupInfo.value = GroupInfo(pin = pin, role = Role.MEMBER)

        try {
            meshManager.joinAsMember(pin)
            startForegroundService()
        } catch (e: SecurityException) {
            Timber.e(e, "加入队伍失败: 权限不足")
            _error.value = "权限不足，请重新授权后重试"
            _state.value = GroupState.IDLE
        } catch (e: Exception) {
            Timber.e(e, "加入队伍失败")
            _error.value = "加入失败: ${e.message}"
            _state.value = GroupState.IDLE
        }
    }

    /**
     * 退出队伍（仅自己退出，队伍继续）
     */
    fun leaveTeam() {
        Timber.d("退出队伍")
        _state.value = GroupState.LEAVING

        stopForegroundService()
        audioPipeline.stop()
        meshManager.stop()

        knownMemberIds.clear()
        _state.value = GroupState.IDLE
        _groupInfo.value = GroupInfo()
    }

    /**
     * 解散队伍（仅 Leader 可操作，全员退出）
     */
    fun disbandTeam() {
        if (_groupInfo.value.role != Role.LEADER) return
        Timber.d("解散队伍")

        stopForegroundService()
        audioPipeline.stop()
        meshManager.stop()

        knownMemberIds.clear()
        _state.value = GroupState.IDLE
        _groupInfo.value = GroupInfo()
        _members.value = emptyList()
    }

    /**
     * 手动触发重连（测试用，模拟断线后自动恢复流程）
     */
    fun reconnect() {
        if (_state.value != GroupState.CONNECTED || isReconnecting) return
        isReconnecting = true
        Timber.d("手动触发重连...")
        val bridge = meshManager.getAudioSocketBridge()
        bridge.setOnDisconnected(null)
        knownMemberIds.clear()
        meshManager.stop()
        // meshManager.stop() 会注销 Wi-Fi Direct Receiver，需要重新注册
        meshManager.getWifiDirectManager().init()
        if (_groupInfo.value.role == Role.LEADER) {
            meshManager.startAsLeader(_groupInfo.value.pin)
        } else {
            meshManager.joinAsMember(_groupInfo.value.pin)
        }
        // 3 秒后允许再次重连，防止快速点击导致状态混乱
        mainHandler.postDelayed({ isReconnecting = false }, 3000L)
    }

    /**
     * GO 掉线处理。只有 GO 指定的 standby 可以晋升，而且晋升前要 BLE 扫 3 秒
     * 确认 GO 真的没了（防止自己信号不好误判 GO 掉线）。
     */
    fun onLeaderLost() {
        if (_state.value != GroupState.CONNECTED || isReconnecting) return
        if (_groupInfo.value.role == Role.LEADER) return
        isReconnecting = true

        val pin = _groupInfo.value.pin
        val isStandby = _groupInfo.value.isStandby
        Timber.w("GO 掉线, isStandby=$isStandby")

        // 停止当前连接
        val bridge = meshManager.getAudioSocketBridge()
        bridge.setOnDisconnected(null)
        knownMemberIds.clear()
        meshManager.stop()
        meshManager.getWifiDirectManager().init()

        if (isStandby) {
            // 备用 GO：先 BLE 扫 3 秒确认 GO 真的没了
            Timber.w("standby: BLE 扫描 3s 确认 GO 是否存活...")
            meshManager.startElectionScan(pin) { _ ->
                // 扫到 GO 广播 → GO 还活着，是我自己信号不好，重连回去
                Timber.w("standby: GO 仍存活，重新加入")
                meshManager.stopElectionScan()
                _groupInfo.value = GroupInfo(pin = pin, role = Role.MEMBER)
                _state.value = GroupState.JOINING
                meshManager.joinAsMember(pin)
                startForegroundService()
                isReconnecting = false
            }
            mainHandler.postDelayed({
                if (!isReconnecting) return@postDelayed
                // 5 秒了还没扫到 → GO 真死了，晋升
                Timber.w("standby: GO 确认死亡，晋升为 Leader")
                meshManager.stopElectionScan()
                val knownMac = _groupInfo.value.selfMac  // 晋升前捕获已知 P2P MAC，写入初始 BLE 广播
                Timber.w("standby: 晋升前 selfMac=\"$knownMac\" (isStandby=${_groupInfo.value.isStandby})")
                _groupInfo.value = GroupInfo(pin = pin, role = Role.LEADER, memberCount = 1)
                meshManager.startAsLeader(pin, knownMac)
                _state.value = GroupState.CONNECTED
                startForegroundService()
                isReconnecting = false
            }, 5000L)
        } else {
            // 非 standby：等 BLE 扫到 GO 广播再启动 Wi-Fi Direct，确保 preferredMac 先设置
            Timber.d("非 standby，BLE 扫描等待 GO/standby...")
            _groupInfo.value = GroupInfo(pin = pin, role = Role.MEMBER)
            _state.value = GroupState.JOINING
            startForegroundService()
            meshManager.startElectionScan(pin) { foundGoMac ->
                Timber.d("非 standby 扫到 GO (MAC=$foundGoMac)，开始连接")
                meshManager.stopElectionScan()
                // 设置 preferredMac 后再启动 discoverPeers，只连这个 MAC
                if (foundGoMac.isNotEmpty() && foundGoMac != "unknown"
                    && foundGoMac != "02:00:00:00:00:00") {
                    meshManager.getWifiDirectManager().preferredMac = foundGoMac
                }
                meshManager.joinAsMember(pin)
                isReconnecting = false
            }
        }
    }

    /**
     * 获取 MeshManager (供外部使用)
     */
    fun getMeshManager(): MeshManager = meshManager

    /**
     * 获取 LeAudioManager (供外部使用)
     */
    fun getLeAudioManager(): LeAudioManager = leAudioManager

    /** 获取 AudioPipeline (供 UI 控制静音等) */
    fun getAudioPipeline(): AudioPipeline = audioPipeline

    // ==================== 内部方法 ====================

    /**
     * 启动前台 Service，防止后台被杀
     */
    private fun startForegroundService() {
        try {
            val intent = Intent(context, CyclinkForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            Timber.d("前台 Service 启动请求已发送")
        } catch (e: Exception) {
            Timber.e(e, "启动前台 Service 失败")
        }
    }

    /**
     * 停止前台 Service
     */
    private fun stopForegroundService() {
        context.stopService(Intent(context, CyclinkForegroundService::class.java))
        Timber.d("前台 Service 已停止")
    }

    private fun promoteToLeader() {
        Timber.d("晋升为 Leader")
        _groupInfo.value = _groupInfo.value.copy(role = Role.LEADER)

        // 重新发布 Wi-Fi Aware 服务
        meshManager.stop()
        meshManager.startAsLeader(_groupInfo.value.pin)
    }

    private fun setupMeshListener() {
        meshManager.setListener(object : MeshManager.MeshListener {
            override fun onPeerDiscovered(peerHandle: PeerHandle, pin: String) {
                Timber.d("Mesh: NAN 发现设备")
                val memberId = peerHandle.hashCode().toString()
                if (knownMemberIds.add(memberId)) {
                    _members.value = _members.value + memberId
                    _groupInfo.value = _groupInfo.value.copy(
                        memberCount = meshManager.getVerifiedPeerCount() + 1
                    )
                }
            }

            override fun onPeerReady(peerHandle: PeerHandle, btAddress: String) {
                Timber.d("Mesh: 设备就绪 bt=$btAddress")
            }

            override fun onBlePeerDiscovered(deviceAddress: String, pin: String) {
                Timber.d("Mesh: BLE 发现设备 $deviceAddress")
                if (knownMemberIds.add(deviceAddress)) {
                    _members.value = _members.value + deviceAddress
                    _groupInfo.value = _groupInfo.value.copy(
                        memberCount = meshManager.getVerifiedPeerCount() + 1
                    )
                }
                // BLE 发现即视为已连接
                _state.value = GroupState.CONNECTED
                mainHandler.post { startForegroundService() }
            }

            override fun onWifiDirectReady() {
                Timber.d("Mesh: Wi-Fi Direct 就绪，启动音频管线")
                val bridge = meshManager.getAudioSocketBridge()
                val pipeline = audioPipeline

                // 设置设备标识（BT MAC 后 4 字节）
                val btMac = android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.address ?: "00:00:00:00"
                val srcId = try {
                    java.lang.Long.parseLong(btMac.replace(":", "").takeLast(8), 16).toInt()
                } catch (e: Exception) { 0 }
                bridge.setSrcId(srcId)
                Timber.d("SrcId: 0x%08x (BT: $btMac)".format(srcId))

                // 注入音频管线引用
                bridge.setAudioPipeline(pipeline)

                // Wi-Fi Direct 就绪后启动音频管线（只启动一次）
                if (pipeline.state.value != AudioPipeline.State.RUNNING) {
                    try {
                        pipeline.start()
                    } catch (e: Exception) {
                        Timber.e(e, "音频管线启动失败")
                    }
                }

                if (groupInfo.value.role == Role.LEADER) {
                    // ===== GO 端: 所有 Member (含第一个) 统一管理 =====
                    val memberBridges = meshManager.getMemberBridges()
                    var standbyMemberId: String? = null  // GO 端跟踪当前 standby

                    // 将第一个连接的 bridge 也纳入 memberBridges
                    val firstMemberId = bridge.connectionId.ifEmpty { "go-self" }
                    memberBridges[firstMemberId] = bridge
                    standbyMemberId = firstMemberId  // 第一个 Member 必定是 standby

                    // 标记为服务端持有者：心跳断开时不关 ServerSocket
                    bridge.isServerOwner = true

                    /** standby 离开后从剩余 Member 中指定新 standby */
                    fun reassignStandbyIfNeeded(leftMemberId: String) {
                        if (leftMemberId != standbyMemberId) return
                        standbyMemberId = null
                        val newStandbyId = memberBridges.keys.firstOrNull()
                        if (newStandbyId != null) {
                            standbyMemberId = newStandbyId
                            memberBridges[newStandbyId]?.sendStandbyDesignation()
                            Timber.w("GO: standby $leftMemberId 离开，指派 $newStandbyId 为新 standby")
                        } else {
                            bridge.needsStandby = true
                            Timber.w("GO: 所有 Member 已断开，下一个连接者将成为 standby")
                        }
                    }

                    // 为某个 bridge 配置统一的收发回调
                    fun setupMemberBridge(b: com.cyclink.app.trans.AudioSocketBridge, memberId: String) {
                        b.setAudioPipeline(pipeline)
                        b.setOnDataReceived { _, pcmData ->
                            pipeline.onRemoteAudioReceived(memberId, pcmData)
                            // 转发给其他成员 (排除来源)
                            memberBridges.forEach { (id, other) ->
                                if (id != memberId && other.connectionState.value) {
                                    other.send(pcmData)
                                }
                            }
                        }
                        b.setOnDisconnected {
                            Timber.d("Member 断开: $memberId (剩余 ${memberBridges.size - 1})")
                            memberBridges.remove(memberId)
                            _groupInfo.value = _groupInfo.value.copy(
                                memberCount = memberBridges.size + 1
                            )
                            reassignStandbyIfNeeded(memberId)
                        }
                    }

                    // 配置第一个 bridge
                    setupMemberBridge(bridge, firstMemberId)

                    // 新 Member 加入的回调
                    bridge.setOnNewConnection { newBridge ->
                        val memberId = newBridge.connectionId
                        Timber.d("新 Member 已连接: $memberId")
                        memberBridges[memberId] = newBridge
                        setupMemberBridge(newBridge, memberId)
                        _groupInfo.value = _groupInfo.value.copy(
                            memberCount = memberBridges.size + 1
                        )
                    }

                    // 采集音频 → 广播给所有 Member
                    pipeline.setOnAudioCaptured { pcmData ->
                        memberBridges.values.forEach {
                            if (it.connectionState.value) it.send(pcmData)
                        }
                    }

                    // 启动 TCP Server（持续 accept，不 break）
                    bridge.setVerifyPin(groupInfo.value.pin)
                    // Member 告知 GO 的真实 MAC → 更新并写入 BLE 广播
                    bridge.onGoMacReceived = { mac ->
                        Timber.w("GO 从 Member 获知自身 P2P MAC: $mac")
                        meshManager.getWifiDirectManager().updateLocalP2pMac(mac)
                    }
                    // 主 bridge 断连后收到新连接时重新注册到 memberBridges
                    bridge.onRebound = { newId ->
                        memberBridges[newId] = bridge
                        standbyMemberId = newId
                        _groupInfo.value = _groupInfo.value.copy(memberCount = memberBridges.size + 1)
                        Timber.w("GO: Member 重连主 bridge: $newId, 设为 standby")
                    }
                    bridge.startServer(
                        p2pManager = meshManager.getWifiDirectManager().getP2pManager(),
                        p2pChannel = meshManager.getWifiDirectManager().getP2pChannel()
                    )
                } else {
                    // ===== Member 端: 单连接 =====
                    pipeline.setOnAudioCaptured { pcmData ->
                        bridge.send(pcmData)
                    }
                    bridge.setOnDataReceived { memberId, pcmData ->
                        pipeline.onRemoteAudioReceived(memberId, pcmData)
                    }
                    bridge.setOnDisconnected {
                        if (_state.value == GroupState.CONNECTED) {
                            Timber.d("TCP 意外断开，启动 Leader 选举...")
                            mainHandler.post { onLeaderLost() }
                        }
                    }
                    bridge.setOnConnectFailed {
                        meshManager.getWifiDirectManager().verifyFailedTryNext()
                    }
                    // GO 返回 Member 自身 MAC + standby 标记
                    // 一旦被指定为 standby 就不撤销（重连时 isFirstConnection=false 不会带 STANDBY）
                    bridge.onMacReceived = { myMac, isStandby ->
                        val keepStandby = isStandby || _groupInfo.value.isStandby
                        _groupInfo.value = _groupInfo.value.copy(selfMac = myMac, isStandby = keepStandby)
                        // 持久化 P2P MAC，下次启动或晋升时可用
                        meshManager.getWifiDirectManager().updateLocalP2pMac(myMac)
                        Timber.w("Member P2P MAC: $myMac, standby=$keepStandby")
                    }
                    // GO 运行时通过 CONTROL 帧指派 standby
                    bridge.onStandbyAssigned = {
                        _groupInfo.value = _groupInfo.value.copy(isStandby = true)
                        Timber.w("Member: 被 GO 指派为 standby")
                    }
                    val goMac = meshManager.getWifiDirectManager().discoveredGoMac
                    val goIp = meshManager.getWifiDirectManager().getGoIpAddress()
                    bridge.connect(goIp, verifyPin = groupInfo.value.pin, goMac = goMac)
                }

                // Wi-Fi Direct 就绪意味着双方已联通，成员数至少 2
                if (_groupInfo.value.memberCount < 2) {
                    _groupInfo.value = _groupInfo.value.copy(memberCount = 2)
                }

                // 原 Leader/Member 分支代码已合并到上面，此处删除旧代码
            }

            override fun onWifiDirectError(error: String) {
                Timber.e("Mesh: Wi-Fi Direct 错误: $error")
                _error.value = "Wi-Fi Direct: $error"
            }

            override fun onLeAudioConnected(peerHandle: PeerHandle, device: BluetoothDevice) {
                Timber.d("Mesh: LE Audio 已连接 ${device.address}")
                // 第一个 LE Audio 连接建立时启动音频管线
                if (audioPipeline.state.value != AudioPipeline.State.RUNNING) {
                    audioPipeline.start()
                }
                _state.value = GroupState.CONNECTED
            }

            override fun onMessageReceived(peerHandle: PeerHandle, data: ByteArray) {
                Timber.d("Mesh: 收到消息: size=${data.size}")
            }

            override fun onPeerLost(peerHandle: PeerHandle) {
                Timber.d("Mesh: 设备断开")
                val memberId = peerHandle.hashCode().toString()
                _members.value = _members.value.filter { it != memberId }
                _groupInfo.value = _groupInfo.value.copy(
                    memberCount = meshManager.getVerifiedPeerCount() + 1
                )
                // 所有 LE Audio 连接断开时停止音频管线
                if (meshManager.getLeAudioConnectedPeers().isEmpty()) {
                    audioPipeline.stop()
                }
            }

            override fun onError(error: String) {
                Timber.e("Mesh 错误: $error")
            }
        })
    }

    /**
     * 生成 6 位数字 PIN 码
     */
    private fun generatePin(): String {
        return (100000..999999).random().toString()
    }
}