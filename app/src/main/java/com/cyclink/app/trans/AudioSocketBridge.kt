package com.cyclink.app.trans

import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import com.cyclink.app.audio.AudioPipeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import timber.log.Timber
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * TCP Socket 音频 + 心跳桥接
 *
 * Cyclink 帧协议 v1.0:
 *   Header 14B: Magic(2B) Version(1B) Type(1B) SeqNum(4B) SrcId(4B) PayLen(2B)
 *   + Payload(N bytes)
 *
 *   Type: 0x00=HEARTBEAT  0x01=AUDIO(1280B PCM)  0x02=CONTROL(预留)
 */
class AudioSocketBridge {

    companion object {
        // 帧协议常量
        private const val MAGIC: Short = 0x434C // "CL"
        private const val VERSION: Byte = 0x01
        private const val TYPE_HEARTBEAT: Byte = 0x00
        private const val TYPE_AUDIO: Byte = 0x01
        private const val TYPE_CONTROL: Byte = 0x02
        private const val HEADER_SIZE = 14
        private const val FRAME_SIZE = AudioPipeline.FRAME_SIZE // 1280

        private const val HEARTBEAT_INTERVAL_MS = 2000L
        private const val HEARTBEAT_TIMEOUT_MS = 6000L
    }

    private var scope = CoroutineScope(Dispatchers.IO)
    private val isRunning = AtomicBoolean(false)
    /** accept 循环独立于数据传输：心跳超时停传输但不停 accept */
    private val isServerRunning = AtomicBoolean(false)
    private val writeLock = Any()

    private var serverSocket: ServerSocket? = null
    private var socket: Socket? = null
    private var dataOut: DataOutputStream? = null
    private var dataIn: DataInputStream? = null

    private var audioPipeline: AudioPipeline? = null
    private var verifyPin: String? = null
    private var srcId: Int = 0 // 本机设备标识

    private var onDataReceived: ((String, ByteArray) -> Unit)? = null
    private var onConnectFailed: (() -> Unit)? = null
    private var onDisconnected: (() -> Unit)? = null
    private var onNewConnection: ((AudioSocketBridge) -> Unit)? = null
    /** Member 收到 GO 返回的自身 P2P MAC + standby 标记时回调 */
    var onMacReceived: ((mac: String, isStandby: Boolean) -> Unit)? = null

    /** Member 收到 GO 的 standby 指派时回调（运行时 CONTROL 帧） */
    var onStandbyAssigned: (() -> Unit)? = null

    /** GO 端: 主 bridge 断连后收到新连接时回调，参数为新 connectionId */
    var onRebound: ((newConnectionId: String) -> Unit)? = null

    private var hadPreviousConnection = false

    /** 当前连接的设备标识 (BT 地址后 4 字节) */
    var connectionId: String = ""

    /** 标记此 bridge 为 TCP Server 持有者，关闭时保留 ServerSocket */
    @Volatile var isServerOwner = false

    /** GO 端: 下一个连接的 Member 是否应被指定为 standby */
    @Volatile var needsStandby = true

    @Volatile private var lastRecvTime = 0L
    @Volatile private var lastSendTime = 0L
    private var seqNum = 0 // 发送序号

    /** 音频帧发送计数 */
    val sendAudioCountFlow = MutableStateFlow(0L)
    /** 音频帧接收计数 */
    val recvAudioCountFlow = MutableStateFlow(0L)
    /** 心跳帧发送计数 */
    val hbSendCountFlow = MutableStateFlow(0L)
    /** 心跳帧接收计数 */
    val hbRecvCountFlow = MutableStateFlow(0L)
    /** TCP 连接状态 */
    val connectionState = MutableStateFlow(false)

    // ==================== 配置方法 ====================

    /** 设置本机设备标识（取 BT MAC 后 4 字节） */
    fun setSrcId(id: Int) { srcId = id }

    fun setVerifyPin(pin: String) { verifyPin = pin }
    fun setAudioPipeline(pipeline: AudioPipeline) { this.audioPipeline = pipeline }
    fun setOnDataReceived(callback: ((String, ByteArray) -> Unit)?) { onDataReceived = callback }
    fun setOnConnectFailed(callback: (() -> Unit)?) { onConnectFailed = callback }
    fun setOnDisconnected(callback: (() -> Unit)?) { onDisconnected = callback }
    /** GO 端: 新的 Member 已通过 PIN 验证，需要创建新 Bridge */
    fun setOnNewConnection(callback: ((AudioSocketBridge) -> Unit)?) { onNewConnection = callback }

    // ==================== 连接管理 ====================

    /** GO 端收到 Member 告知的 GO MAC 时回调 */
    var onGoMacReceived: ((String) -> Unit)? = null

    /** Leader: 启动 TCP Server */
    fun startServer(
        port: Int = 12345,
        p2pManager: WifiP2pManager? = null,
        p2pChannel: WifiP2pManager.Channel? = null
    ) {
        if (isServerRunning.get()) return
        scope = CoroutineScope(Dispatchers.IO)
        isServerRunning.set(true)
        isRunning.set(true)

        scope.launch {
            try {
                serverSocket = ServerSocket(port)
                Timber.d("Server 已启动，监听 $port")

                while (isServerRunning.get()) {
                    val clientSocket = serverSocket!!.accept()
                    Timber.d("Client 已连接 ${clientSocket.inetAddress}")
                    val out = DataOutputStream(clientSocket.outputStream)
                    val input = DataInputStream(clientSocket.inputStream)

                    val giveStandby = needsStandby
                    if (handleVerifyHandshake(clientSocket, input, out, p2pManager, p2pChannel, giveStandby)) {
                        Timber.d("验证通过，开始帧传输, standby=$giveStandby")
                        if (giveStandby) {
                            needsStandby = false
                        }
                        if (socket == null) {
                            // 主 bridge 收到连接（首次或断连后的重连）
                            socket = clientSocket
                            dataOut = out
                            dataIn = input
                            connectionId = clientSocket.inetAddress.hostAddress ?: "unknown"
                            if (hadPreviousConnection) {
                                onRebound?.invoke(connectionId)
                            }
                            hadPreviousConnection = true
                            startTransfer()
                        } else {
                            // 后续连接: 创建新 bridge 实例
                            val newBridge = AudioSocketBridge()
                            newBridge.srcId = srcId
                            newBridge.verifyPin = verifyPin
                            newBridge.audioPipeline = audioPipeline
                            newBridge.apply {
                                socket = clientSocket
                                dataOut = out
                                dataIn = input
                                connectionId = clientSocket.inetAddress.hostAddress ?: "unknown"
                                scope = CoroutineScope(Dispatchers.IO)
                                isRunning.set(true)
                            }
                            onNewConnection?.invoke(newBridge)
                            newBridge.startTransfer()
                        }
                    } else {
                        Timber.d("验证失败，关闭连接等待下一个")
                        try { input.close() } catch (_: Exception) {}
                        try { out.close() } catch (_: Exception) {}
                        try { clientSocket.close() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "Server 失败")
                isServerRunning.set(false)
                isRunning.set(false)
            }
        }
    }

    /** Member: 连接 Leader（含验证握手 + MAC 交换） */
    @JvmOverloads
    fun connect(host: String = "192.168.49.1", port: Int = 12345, verifyPin: String? = null, goMac: String? = null) {
        if (isRunning.get()) return
        scope = CoroutineScope(Dispatchers.IO)
        isRunning.set(true)

        scope.launch {
            try {
                Timber.d("正在连接 $host:$port")
                socket = Socket(host, port)
                dataOut = DataOutputStream(socket!!.outputStream)
                dataIn = DataInputStream(socket!!.inputStream)

                // 验证握手 + MAC 交换
                if (verifyPin != null) {
                    // 构建握手消息: CYCLINK:VERIFY:pin[:GO_MAC=mac]
                    val msg = buildString {
                        append("CYCLINK:VERIFY:$verifyPin")
                        if (!goMac.isNullOrEmpty()) append(":GO_MAC=$goMac")
                        append("\n")
                    }
                    dataOut!!.write(msg.toByteArray())
                    dataOut!!.flush()
                    // 逐字节读到 \n 为止（不吞掉后续二进制帧数据）
                    val respSb = StringBuilder()
                    while (true) {
                        val b = dataIn!!.read()
                        if (b == -1 || b == '\n'.code) break
                        respSb.append(b.toChar())
                    }
                    val respStr = respSb.toString().trim()
                    Timber.d("TCP 验证响应: '$respStr'")
                    if (!respStr.startsWith("CYCLINK:OK")) {
                        Timber.e("验证失败: $respStr")
                        closeQuietly()
                        isRunning.set(false)
                        onConnectFailed?.invoke()
                        return@launch
                    }
                    // 解析 GO 返回的自身 MAC + standby 标记
                    val afterOk = respStr.removePrefix("CYCLINK:OK")
                    val isStandby = afterOk.contains(":STANDBY=true")
                    val yourMac = afterOk
                        .substringAfter(":YOUR_MAC=", "")
                        .substringBefore(":STANDBY=")
                        .takeIf { it.isNotEmpty() }
                    if (yourMac != null) {
                        Timber.w("Member 自身 P2P MAC: $yourMac, standby=$isStandby")
                        onMacReceived?.invoke(yourMac, isStandby)
                    }
                }

                Timber.d("已验证通过，开始帧传输")
                startTransfer()
            } catch (e: Exception) {
                Timber.e(e, "连接失败")
                isRunning.set(false)
                onConnectFailed?.invoke()
            }
        }
    }

    fun stop() {
        isRunning.set(false)
        isServerRunning.set(false)
        connectionState.value = false
        closeQuietly()
        scope.cancel()
        Timber.d("已停止: 音频发=${sendAudioCountFlow.value}/收=${recvAudioCountFlow.value}, 心跳发=${hbSendCountFlow.value}/收=${hbRecvCountFlow.value}")
    }

    /**
     * 静默关闭连接资源
     * @param closeServer false 时保留 ServerSocket（心跳超时断开 Member 不杀服务端 accept 循环）
     */
    private fun closeQuietly(closeServer: Boolean = true) {
        try { dataIn?.close() } catch (_: Exception) {}
        try { dataOut?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        if (closeServer) {
            try { serverSocket?.close() } catch (_: Exception) {}
        }
        socket = null; dataOut = null; dataIn = null
    }

    // ==================== 发送 ====================

    /** 发送音频帧 */
    fun send(data: ByteArray) {
        if (!isRunning.get()) return
        try {
            synchronized(writeLock) {
                val out = dataOut ?: return
                out.writeShort(MAGIC.toInt())
                out.writeByte(VERSION.toInt())
                out.writeByte(TYPE_AUDIO.toInt())
                out.writeInt(++seqNum)
                out.writeInt(srcId)
                out.writeShort(FRAME_SIZE)
                out.write(data)
                out.flush()
            }
            sendAudioCountFlow.value++
            lastSendTime = System.currentTimeMillis()
        } catch (e: Exception) {
            Timber.e(e, "发送音频失败")
        }
    }

    /** 发送心跳帧 */
    private fun sendHeartbeat() {
        if (!isRunning.get()) return
        try {
            synchronized(writeLock) {
                val out = dataOut ?: return
                out.writeShort(MAGIC.toInt())
                out.writeByte(VERSION.toInt())
                out.writeByte(TYPE_HEARTBEAT.toInt())
                out.writeInt(++seqNum)
                out.writeInt(srcId)
                out.writeShort(0) // PayLen = 0
                out.flush()
            }
            hbSendCountFlow.value++
            lastSendTime = System.currentTimeMillis()
        } catch (e: Exception) {
            Timber.e(e, "发送心跳失败")
        }
    }

    /** 心跳补位：2 秒无音频时补发心跳 */
    private suspend fun keepaliveLoop() {
        while (isRunning.get()) {
            delay(HEARTBEAT_INTERVAL_MS)
            if (System.currentTimeMillis() - lastSendTime >= HEARTBEAT_INTERVAL_MS) {
                sendHeartbeat()
            }
        }
    }

    // ==================== 接收 ====================

    private suspend fun startTransfer() {
        lastRecvTime = System.currentTimeMillis()
        lastSendTime = System.currentTimeMillis()
        connectionState.value = true

        // 心跳发送协程
        scope.launch { keepaliveLoop() }

        // 接收协程
        scope.launch {
            val audioBuf = ByteArray(FRAME_SIZE)
            try {
                socket?.soTimeout = HEARTBEAT_INTERVAL_MS.toInt()
                while (isRunning.get()) {
                    checkHeartbeat()

                    val input = dataIn ?: break

                    // 读 Header（带超时，方便心跳检测）
                    val magic: Short
                    try {
                        magic = input.readShort()
                    } catch (e: java.net.SocketTimeoutException) {
                        continue
                    }
                    if (magic != MAGIC) {
                        Timber.w("Magic 不匹配: 0x%04x".format(magic))
                        synRecover(input)
                        continue
                    }
                    val version = input.readByte()
                    val type = input.readByte()
                    val rxSeq = input.readInt()
                    val rxSrcId = input.readInt()
                    val payLen = input.readUnsignedShort()

                    lastRecvTime = System.currentTimeMillis()

                    // 读 Payload
                    when (type) {
                        TYPE_HEARTBEAT -> { hbRecvCountFlow.value++ }
                        TYPE_AUDIO -> {
                            if (payLen == FRAME_SIZE && safeReadFully(input, audioBuf, FRAME_SIZE)) {
                                onDataReceived?.invoke(connectionId, audioBuf.copyOf())
                                recvAudioCountFlow.value++
                            }
                        }
                        TYPE_CONTROL -> {
                            val ctrlBuf = ByteArray(payLen.coerceAtMost(256))
                            if (safeReadFully(input, ctrlBuf, ctrlBuf.size)) {
                                handleControlFrame(ctrlBuf)
                            }
                        }
                        else -> {
                            safeSkip(input, payLen)
                        }
                    }
                }
            } catch (e: Exception) {
                if (isRunning.get()) Timber.e(e, "接收异常")
            }
            Timber.d("连接结束: 音频发=${sendAudioCountFlow.value}/收=${recvAudioCountFlow.value}, 心跳发=${hbSendCountFlow.value}/收=${hbRecvCountFlow.value}")
            isRunning.set(false)
            connectionState.value = false
            onDisconnected?.invoke()
        }
    }

    /** Magic 不匹配时逐字节右移恢复帧同步 */
    private fun synRecover(input: DataInputStream) {
        try {
            // 设置短超时，逐字节找 Magic 的第一个字节 0x43
            socket?.soTimeout = 1000
            while (isRunning.get()) {
                val b = try { input.readByte() } catch (_: java.net.SocketTimeoutException) { break }
                if (b == 0x43.toByte()) {
                    // 找到 0x43，检查下一个字节是不是 0x4C
                    val b2 = try { input.readByte() } catch (_: Exception) { break }
                    if (b2 == 0x4C.toByte()) {
                        Timber.d("帧同步恢复成功")
                        socket?.soTimeout = HEARTBEAT_INTERVAL_MS.toInt()
                        return
                    }
                }
            }
        } catch (e: Exception) {
            Timber.w("同步恢复异常: ${e.message}")
        }
        socket?.soTimeout = HEARTBEAT_INTERVAL_MS.toInt()
    }

    private fun checkHeartbeat() {
        val elapsed = System.currentTimeMillis() - lastRecvTime
        if (elapsed > HEARTBEAT_TIMEOUT_MS && isRunning.get()) {
            Timber.w("心跳超时 ${elapsed / 1000}s，连接断开")
            isRunning.set(false)
            connectionState.value = false
            // 服务端持有者只关数据连接，保留 ServerSocket 继续 accept
            closeQuietly(closeServer = !isServerOwner)
        }
    }

    /** 安全读取指定字节数（处理 timeout 和 EOF） */
    private fun safeReadFully(input: DataInputStream, buf: ByteArray, len: Int): Boolean {
        var offset = 0
        try {
            while (offset < len) {
                val n = input.read(buf, offset, len - offset)
                if (n < 0) return false
                offset += n
            }
            return true
        } catch (e: Exception) {
            return false
        }
    }

    /** 安全跳过指定字节数 */
    private fun safeSkip(input: DataInputStream, len: Int) {
        var remaining = len.toLong()
        try {
            while (remaining > 0) {
                remaining -= input.skip(remaining)
            }
        } catch (_: Exception) {}
    }

    // ==================== CONTROL 帧 ====================

    /** GO 端: 发送 standby 指派给指定 Member */
    fun sendStandbyDesignation() {
        sendControl("""{"type":"standby"}""".toByteArray())
    }

    /** 发送 CONTROL 帧 */
    private fun sendControl(payload: ByteArray) {
        if (!isRunning.get()) return
        try {
            synchronized(writeLock) {
                val out = dataOut ?: return
                out.writeShort(MAGIC.toInt())
                out.writeByte(VERSION.toInt())
                out.writeByte(TYPE_CONTROL.toInt())
                out.writeInt(++seqNum)
                out.writeInt(srcId)
                out.writeShort(payload.size)
                out.write(payload)
                out.flush()
            }
        } catch (e: Exception) {
            Timber.e(e, "发送 CONTROL 帧失败")
        }
    }

    /** 处理收到的 CONTROL 帧 */
    private fun handleControlFrame(payload: ByteArray) {
        try {
            val json = JSONObject(String(payload))
            when (json.optString("type")) {
                "standby" -> {
                    Timber.w("收到 GO 的 standby 指派")
                    onStandbyAssigned?.invoke()
                }
                else -> Timber.d("未知 CONTROL 类型: ${json.optString("type")}")
            }
        } catch (e: Exception) {
            Timber.w(e, "CONTROL 帧解析失败")
        }
    }

    // ==================== 验证握手 + MAC 交换 ====================

    /**
     * GO 端处理验证握手:
     * 1. 解析 "CYCLINK:VERIFY:pin[:GO_MAC=mac]"
     * 2. 如果 Member 告知了 GO 的 MAC，回调通知外层
     * 3. 验证 PIN
     * 4. 查询 Member 的 P2P MAC (requestGroupInfo)
     * 5. 发送 "CYCLINK:OK[:YOUR_MAC=mac][:STANDBY=true]"
     */
    private suspend fun handleVerifyHandshake(
        clientSocket: Socket,
        input: DataInputStream,
        output: DataOutputStream,
        p2pManager: WifiP2pManager?,
        p2pChannel: WifiP2pManager.Channel?,
        isFirstMember: Boolean = false
    ): Boolean {
        if (verifyPin == null) return true
        try {
            clientSocket.soTimeout = 5000
            val buf = ByteArray(128)
            val len = input.read(buf)
            if (len <= 0) return false
            val msg = String(buf, 0, len).trim()
            Timber.d("收到验证请求: '$msg'")
            if (!msg.startsWith("CYCLINK:VERIFY:")) {
                output.write("CYCLINK:FAIL\n".toByteArray())
                output.flush()
                return false
            }

            // 解析: "CYCLINK:VERIFY:pin" 或 "CYCLINK:VERIFY:pin:GO_MAC=xx:xx:xx:xx:xx:xx"
            val afterPrefix = msg.substringAfter("CYCLINK:VERIFY:")
            val pin = afterPrefix.substringBefore(":")
            val goMac = afterPrefix.substringAfter(":GO_MAC=", "").takeIf { it.isNotEmpty() }

            // Member 告知了 GO 的 MAC → 通知外层更新
            if (goMac != null) {
                Timber.w("收到 Member 告知的 GO P2P MAC: $goMac")
                onGoMacReceived?.invoke(goMac)
            }

            if (pin != verifyPin) {
                Timber.w("PIN 不匹配: 期望 $verifyPin, 收到 $pin")
                output.write("CYCLINK:FAIL\n".toByteArray())
                output.flush()
                return false
            }

            // 查询 Member 的 P2P MAC
            val memberMac = queryMemberMac(clientSocket.inetAddress.hostAddress, p2pManager, p2pChannel)

            // 发送 OK + YOUR_MAC
            val response = buildString {
                append("CYCLINK:OK")
                if (memberMac != null) append(":YOUR_MAC=$memberMac")
                if (isFirstMember) append(":STANDBY=true")
                append("\n")
            }
            Timber.d("握手响应: '${response.trim()}'")
            output.write(response.toByteArray())
            output.flush()
            clientSocket.soTimeout = 0
            return true
        } catch (e: Exception) {
            Timber.d("验证握手异常: ${e.message}")
        }
        return false
    }

    /** 通过 requestGroupInfo 查询新连接 Member 的 P2P MAC */
    private suspend fun queryMemberMac(
        clientIp: String?,
        p2pManager: WifiP2pManager?,
        p2pChannel: WifiP2pManager.Channel?
    ): String? {
        if (p2pManager == null || p2pChannel == null || clientIp == null) return null
        return try {
            suspendCancellableCoroutine { cont ->
                p2pManager.requestGroupInfo(p2pChannel) { group: WifiP2pGroup? ->
                    val clients = group?.clientList ?: emptyList()
                    Timber.d("GroupInfo 客户端列表: ${clients.map { "${it.deviceName}(${it.deviceAddress})" }}")
                    // clientList 按连接顺序排列，最后加入的就是当前握手的 Member
                    val mac = clients.lastOrNull()?.deviceAddress
                    cont.resume(mac)
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "查询 Member MAC 异常")
            null
        }
    }
}
