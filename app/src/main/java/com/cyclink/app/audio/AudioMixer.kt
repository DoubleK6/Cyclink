package com.cyclink.app.audio

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 音频混音器 - 多路 PCM 叠加
 *
 * 混音策略：
 * 1. 单人说 -> 全量输出
 * 2. 多人同时说 -> 音量最大者优先，其余衰减到 30%
 * 3. 短暂静音后恢复平等状态
 */
class AudioMixer {

    companion object {
        /**
         * 计算 PCM 16-bit 单声道数据的均方根音量 (RMS)
         * @param pcmData PCM 原始数据
         * @return RMS 值, 范围约 0 ~ 32768
         */
        fun calculateRms(pcmData: ByteArray): Double {
            if (pcmData.size < 2) return 0.0
            var sum = 0.0
            for (i in pcmData.indices step 2) {
                if (i + 1 < pcmData.size) {
                    val sample = ((pcmData[i + 1].toInt() shl 8) or (pcmData[i].toInt() and 0xFF)).toShort()
                    sum += (sample.toDouble() * sample.toDouble())
                }
            }
            val samples = pcmData.size / 2
            return kotlin.math.sqrt(sum / samples)
        }
    }

    // 当前活跃的音频流: nodeId -> PCM 数据
    private val activeStreams = ConcurrentHashMap<String, AudioStream>()

    // 上一帧的主要说话者
    private var dominantSpeaker: String? = null

    // 静音计数器
    private var silenceCounter = 0

    private data class AudioStream(
        val pcmData: ByteArray,
        val rms: Double, // 均方根音量
        val timestamp: Long
    )

    /**
     * 添加一路音频流
     */
    fun addStream(nodeId: String, pcmData: ByteArray) {
        val rms = calculateRms(pcmData)
        activeStreams[nodeId] = AudioStream(
            pcmData = pcmData.copyOf(),
            rms = rms,
            timestamp = System.currentTimeMillis()
        )
    }

    /**
     * 混音并返回 PCM 数据
     * 音量最大者优先，其余衰减
     */
    fun mix(): ByteArray {
        if (activeStreams.isEmpty()) {
            silenceCounter++
            return ByteArray(0)
        }

        val entries = activeStreams.entries.sortedByDescending { it.value.rms }

        if (entries.size == 1) {
            silenceCounter = 0
            dominantSpeaker = entries[0].key
            return entries[0].value.pcmData
        }

        // 多人说话：音量最大者优先
        val dominant = entries[0]
        val others = entries.drop(1)

        dominantSpeaker = dominant.key
        silenceCounter = 0

        // TODO: 实现 PCM 叠加混音（dominant 全量 + others * 0.3）
        return dominant.value.pcmData
    }

    /**
     * 计算 PCM 数据的均方根音量 (委托给 companion object)
     */
    private fun calculateRms(pcmData: ByteArray): Double = Companion.calculateRms(pcmData)

    /**
     * 清理超时的音频流（> 500ms 未更新）
     */
    fun cleanup() {
        val now = System.currentTimeMillis()
        activeStreams.entries.removeAll { now - it.value.timestamp > 500 }
    }
}