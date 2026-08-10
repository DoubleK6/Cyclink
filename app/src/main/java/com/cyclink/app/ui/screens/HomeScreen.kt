package com.cyclink.app.ui.screens

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Login
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.PhoneInTalk
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.cyclink.app.CyclinkApp
import com.cyclink.app.group.GroupManager
import com.cyclink.app.ui.components.AudioStatusPanel

@Suppress("DEPRECATION")
@Composable
fun HomeScreen() {
    val groupManager = CyclinkApp.instance.groupManager
    val groupState by groupManager.state.collectAsState()
    val groupInfo by groupManager.groupInfo.collectAsState()
    val groupError by groupManager.error.collectAsState()

    var showPinDialog by remember { mutableStateOf(false) }
    var pinInput by remember { mutableStateOf("") }
    var createdPin by remember { mutableStateOf<String?>(null) }
    var showExitDialog by remember { mutableStateOf(false) }

    val context = LocalContext.current

    // 系统返回键处理
    BackHandler(enabled = groupState != GroupManager.GroupState.IDLE) {
        when (groupState) {
            GroupManager.GroupState.CREATING, GroupManager.GroupState.JOINING -> {
                groupManager.leaveTeam()
            }
            GroupManager.GroupState.CONNECTED -> {
                showExitDialog = true
            }
            else -> {}
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "骑行畅聊",
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Cyclink",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "摩托车无网即时通讯",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )

            // 创建/加入按钮仅 IDLE 时显示，已连接后隐藏释放空间
            if (groupState == GroupManager.GroupState.IDLE) {
                Spacer(modifier = Modifier.height(32.dp))

                Button(
                    onClick = {
                        val pin = groupManager.createTeam()
                        createdPin = pin
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("创建队伍", style = MaterialTheme.typography.titleMedium)
                }

                Spacer(modifier = Modifier.height(16.dp))

                OutlinedButton(
                    onClick = { showPinDialog = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Login,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("加入队伍", style = MaterialTheme.typography.titleMedium)
                }
            }

            // 当前状态提示
            Spacer(modifier = Modifier.height(12.dp))
            when (groupState) {
                GroupManager.GroupState.CREATING -> {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("正在创建队伍…", style = MaterialTheme.typography.bodyMedium)
                }
                GroupManager.GroupState.JOINING -> {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("正在加入队伍…", style = MaterialTheme.typography.bodyMedium)
                }
                GroupManager.GroupState.CONNECTED -> {
                    // 已连接状态
                    Text(
                        text = "已连接 | ${groupInfo.memberCount} 人在线",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "PIN: ${groupInfo.pin}",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    // 麦克风 + 扬声器静音 + 听筒/扬声器切换
                    val pipeline = groupManager.getAudioPipeline()
                    var isMicMuted by remember { mutableStateOf(false) }
                    var isSpeakerMuted by remember { mutableStateOf(false) }
                    val isSpeakerphoneOn by pipeline.isSpeakerphoneOn.collectAsState()
                    val isBtConnected by pipeline.isBluetoothHeadsetConnected.collectAsState()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        FilledTonalButton(
                            onClick = {
                                isMicMuted = !isMicMuted
                                pipeline.isMicMuted = isMicMuted
                            },
                            modifier = Modifier.height(44.dp).weight(1f),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = if (isMicMuted)
                                    MaterialTheme.colorScheme.errorContainer
                                else
                                    MaterialTheme.colorScheme.primaryContainer
                            )
                        ) {
                            Icon(
                                imageVector = if (isMicMuted) Icons.Default.MicOff else Icons.Default.Mic,
                                contentDescription = if (isMicMuted) "麦克风已静音" else "麦克风已开启",
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        FilledTonalButton(
                            onClick = {
                                isSpeakerMuted = !isSpeakerMuted
                                pipeline.isSpeakerMuted = isSpeakerMuted
                            },
                            modifier = Modifier.height(44.dp).weight(1f),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = if (isSpeakerMuted)
                                    MaterialTheme.colorScheme.errorContainer
                                else
                                    MaterialTheme.colorScheme.primaryContainer
                            )
                        ) {
                            Icon(
                                imageVector = if (isSpeakerMuted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                                contentDescription = if (isSpeakerMuted) "扬声器已静音" else "扬声器已开启",
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        // 听筒/扬声器/蓝牙路由切换
                        FilledTonalButton(
                            onClick = {
                                if (!isBtConnected) {
                                    pipeline.toggleSpeakerphone()
                                }
                            },
                            modifier = Modifier.height(44.dp).weight(1f),
                            enabled = !isBtConnected,
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = if (isBtConnected)
                                    MaterialTheme.colorScheme.tertiaryContainer
                                else if (isSpeakerphoneOn)
                                    MaterialTheme.colorScheme.primaryContainer
                                else
                                    MaterialTheme.colorScheme.secondaryContainer
                            )
                        ) {
                            Icon(
                                imageVector = if (isBtConnected) Icons.Default.Bluetooth
                                    else if (isSpeakerphoneOn) Icons.Default.Campaign
                                    else Icons.Default.PhoneInTalk,
                                contentDescription = if (isBtConnected) "蓝牙耳机"
                                    else if (isSpeakerphoneOn) "扬声器模式" else "听筒模式",
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // 音频收发状态指示器
                    val sendLevel by pipeline.sendAudioLevel.collectAsState()
                    val recvLevel by pipeline.recvAudioLevel.collectAsState()
                    val bridge = groupManager.getMeshManager().getAudioSocketBridge()
                    val sendAudioCount by bridge.sendAudioCountFlow.collectAsState()
                    val recvAudioCount by bridge.recvAudioCountFlow.collectAsState()
                    val hbSendCount by bridge.hbSendCountFlow.collectAsState()
                    val hbRecvCount by bridge.hbRecvCountFlow.collectAsState()
                    // GO 端: 通过 memberCount 判断 (memberBridges.size + 1 > 1 表示有人在线)
                    // Member 端: 通过自身 bridge 的连接状态判断
                    val isConnectedByBridge by bridge.connectionState.collectAsState()
                    val isConnected = if (groupInfo.role == GroupManager.Role.LEADER) {
                        groupInfo.memberCount > 1
                    } else {
                        isConnectedByBridge
                    }

                    AudioStatusPanel(
                        sendLevel = sendLevel,
                        recvLevel = recvLevel,
                        sendAudioCount = sendAudioCount,
                        recvAudioCount = recvAudioCount,
                        hbSendCount = hbSendCount,
                        hbRecvCount = hbRecvCount,
                        isConnected = isConnected
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    // 查看 PIN 码 + 退出 同一行
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = { groupManager.reconnect() },
                            modifier = Modifier.height(44.dp).weight(1f)
                        ) {
                            Text("重连", style = MaterialTheme.typography.bodyMedium)
                        }

                        OutlinedButton(
                            onClick = { createdPin = groupInfo.pin },
                            modifier = Modifier.height(44.dp).weight(1f)
                        ) {
                            Text("PIN码", style = MaterialTheme.typography.bodyMedium)
                        }

                        if (groupInfo.role == GroupManager.Role.LEADER) {
                            Button(
                                onClick = { groupManager.disbandTeam() },
                                modifier = Modifier.height(44.dp).weight(1f),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error
                                )
                            ) {
                                Text("解散队伍", style = MaterialTheme.typography.bodyMedium)
                            }
                        } else {
                            Button(
                                onClick = { groupManager.leaveTeam() },
                                modifier = Modifier.height(44.dp).weight(1f),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error
                                )
                            ) {
                                Text("退出队伍", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
                else -> {}
            }

            groupError?.let { msg ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(msg, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    // 创建队伍成功 / 查看 PIN 码弹窗
    createdPin?.let { pin ->
        AlertDialog(
            onDismissRequest = { createdPin = null },
            title = { Text("队伍 PIN 码") },
            text = {
                Column {
                    Text("请将 PIN 码告知骑友：")
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = pin,
                        style = MaterialTheme.typography.displayLarge,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { createdPin = null }) {
                    Text("关闭")
                }
            }
        )
    }

    // 加入队伍弹窗
    if (showPinDialog) {
        AlertDialog(
            onDismissRequest = { showPinDialog = false; pinInput = "" },
            title = { Text("加入队伍") },
            text = {
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = { if (it.length <= 6) pinInput = it.filter { c -> c.isDigit() } },
                    label = { Text("请输入 6 位 PIN 码") },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = KeyboardType.Number
                    ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (pinInput.length == 6) {
                            groupManager.joinTeam(pinInput)
                            showPinDialog = false
                            pinInput = ""
                        }
                    },
                    enabled = pinInput.length == 6
                ) {
                    Text("加入")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPinDialog = false; pinInput = "" }) {
                    Text("取消")
                }
            }
        )
    }

    // 退出确认弹窗（CONNECTED 状态下按返回键触发）
    if (showExitDialog) {
        val isLeader = groupInfo.role == GroupManager.Role.LEADER
        AlertDialog(
            onDismissRequest = { showExitDialog = false },
            title = { Text(if (isLeader) "解散队伍" else "退出队伍") },
            text = {
                Text(
                    if (isLeader) "解散队伍后所有队员将断开连接，确定要解散吗？"
                    else "退出队伍后仍可重新加入，确定要退出吗？"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showExitDialog = false
                        if (isLeader) groupManager.disbandTeam() else groupManager.leaveTeam()
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(if (isLeader) "解散" else "退出")
                }
            },
            dismissButton = {
                TextButton(onClick = { showExitDialog = false }) {
                    Text("取消")
                }
            }
        )
    }
}