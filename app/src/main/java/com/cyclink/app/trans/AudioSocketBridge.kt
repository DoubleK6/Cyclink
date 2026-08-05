package com.cyclink.app.trans

import com.cyclink.app.audio.AudioPipeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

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
        private const val HEADER_SIZE = 14
        private const val FRAME_SIZE = AudioPipeline.FRAME_SIZE // 1280

        private const val HEARTBEAT_INTERVAL_MS = 2000L
        private const val HEARTBEAT_TIMEOUT_MS = 6000L
    }

    private var scope = CoroutineScope(Dispatchers.IO)
    private val isRunning = AtomicBoolean(false)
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

    /** 当前连接的设备标识 (BT 地址后 4 字节) */
    var connectionId: String = ""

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

    /** Leader: 启动 TCP Server */
    fun startServer(port: Int = 12345) {
        if (isRunning.get()) return
        scope = CoroutineScope(Dispatchers.IO)
        isRunning.set(true)

        scope.launch {
            try {
                serverSocket = ServerSocket(port)
                Timber.d("Server 已启动，监听 $port")

                var isFirstConnection = true
                while (isRunning.get()) {
                    val clientSocket = serverSocket!!.accept()
                    Timber.d("Client 已连接 ${clientSocket.inetAddress}")
                    val out = DataOutputStream(clientSocket.outputStream)
                    val input = DataInputStream(clientSocket.inputStream)

                    if (handleVerifyHandshake(clientSocket, input, out)) {
                        Timber.d("验证通过，开始帧传输")
                        if (isFirstConnection) {
                            // 第一个连接: 使用当前 bridge 实例
                            socket = clientSocket
                            dataOut = out
                            dataIn = input
                            connectionId = clientSocket.inetAddress.hostAddress ?: "unknown"
                            startTransfer()
                            isFirstConnection = false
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
                isRunning.set(false)
            }
        }
    }

    /** Member: 连接 Leader（含验证握手） */
    @JvmOverloads
    fun connect(host: String = "192.168.49.1", port: Int = 12345, verifyPin: String? = null) {
        if (isRunning.get()) return
        scope = CoroutineScope(Dispatchers.IO)
        isRunning.set(true)

        scope.launch {
            try {
                Timber.d("正在连接 $host:$port")
                socket = Socket(host, port)
                dataOut = DataOutputStream(socket!!.outputStream)
                dataIn = DataInputStream(socket!!.inputStream)

                // 验证握手
                if (verifyPin != null) {
                    val msg = "CYCLINK:VERIFY:$verifyPin\n"
                    dataOut!!.write(msg.toByteArray())
                    dataOut!!.flush()
                    val respBuf = ByteArray(32)
                    val len = dataIn!!.read(respBuf)
                    val respStr = if (len > 0) String(respBuf, 0, len).trim() else ""
                    Timber.d("TCP 验证响应: '$respStr'")
                    if (respStr != "CYCLINK:OK") {
                        Timber.e("验证失败: $respStr")
                        closeQuietly()
                        isRunning.set(false)
                        onConnectFailed?.invoke()
                        return@launch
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
        connectionState.value = false
        closeQuietly()
        scope.cancel()
        Timber.d("已停止: 音频发=${sendAudioCountFlow.value}/收=${recvAudioCountFlow.value}, 心跳发=${hbSendCountFlow.value}/收=${hbRecvCountFlow.value}")
    }

    private fun closeQuietly() {
        try { dataIn?.close() } catch (_: Exception) {}
        try { dataOut?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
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
            closeQuietly()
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

    // ==================== 验证握手 ====================

    private fun handleVerifyHandshake(
        clientSocket: Socket,
        input: DataInputStream,
        output: DataOutputStream
    ): Boolean {
        if (verifyPin == null) return true
        try {
            clientSocket.soTimeout = 5000
            val buf = ByteArray(128)
            val len = input.read(buf)
            if (len <= 0) return false
            val msg = String(buf, 0, len).trim()
            Timber.d("收到验证请求: '$msg'")
            if (msg.startsWith("CYCLINK:VERIFY:")) {
                val receivedPin = msg.substringAfter("CYCLINK:VERIFY:").trim()
                if (receivedPin == verifyPin) {
                    output.write("CYCLINK:OK\n".toByteArray())
                    output.flush()
                    clientSocket.soTimeout = 0
                    return true
                }
            }
            output.write("CYCLINK:FAIL\n".toByteArray())
            output.flush()
        } catch (e: Exception) {
            Timber.d("验证握手异常: ${e.message}")
        }
        return false
    }
}
