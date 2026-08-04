package com.cyclink.app.bluetooth

import android.media.AudioManager

/**
 * 头盔 HFP 管理器
 *
 * 管理手机与头盔蓝牙耳机（维迈通等）的 HFP 连接
 * 负责将混音后的音频路由至头盔，从头盔获取麦克风输入
 */
class HelmetHfpManager(
    private val audioManager: AudioManager
) {

    private var isConnected = false

    /**
     * 头盔连接状态
     */
    fun isHelmetConnected(): Boolean = isConnected

    /**
     * 切换到通话模式（启用 SCO 通道）
     */
    fun startCommunication() {
        // TODO: 监听 BluetoothHeadset 状态
        // 若已连接 HFP 设备，切换到通话模式
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        // TODO: audioManager.startBluetoothSco()
        isConnected = true
    }

    /**
     * 结束通话模式
     */
    fun stopCommunication() {
        // TODO: audioManager.stopBluetoothSco()
        audioManager.mode = AudioManager.MODE_NORMAL
        isConnected = false
    }

    /**
     * 从头盔麦克风获取音频输入
     */
    fun getAudioSource(): Int {
        return if (isConnected) {
            // 头盔连接时使用 VOICE_COMMUNICATION 源（HFP 上行）
            android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            // 无头盔时使用手机麦克风
            android.media.MediaRecorder.AudioSource.MIC
        }
    }

    /**
     * 配置音频输出路由
     */
    @Suppress("DEPRECATION")
    fun configureAudioOutput() {
        if (isConnected) {
            // 设置为通话模式，音频自动路由至 HFP（头盔）
            audioManager.isSpeakerphoneOn = false
        } else {
            // 使用手机扬声器
            audioManager.isSpeakerphoneOn = true
        }
    }
}