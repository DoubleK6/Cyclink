package com.cyclink.app.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cyclink.app.ui.theme.DarkSurfaceVariant
import com.cyclink.app.ui.theme.ErrorRed
import com.cyclink.app.ui.theme.Green700
import com.cyclink.app.ui.theme.MemberSpeaking
import com.cyclink.app.ui.theme.TextSecondary

/**
 * 单条音频电平指示条
 *
 * @param level 音频电平 0.0f ~ 1.0f
 * @param label 标签文字 ("发送" / "接收")
 * @param barColor 电平条颜色
 */
@Composable
fun AudioLevelBar(
    level: Float,
    label: String,
    barColor: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier
) {
    val animatedLevel by animateFloatAsState(
        targetValue = level,
        animationSpec = tween(durationMillis = 100),
        label = "audioLevel"
    )
    val isActive = animatedLevel > 0.02f

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.width(44.dp)
        )

        // 电平百分比数值
        Text(
            text = "${(animatedLevel * 100).toInt()}%",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
            modifier = Modifier.width(36.dp)
        )

        Spacer(modifier = Modifier.width(8.dp))

        Box(
            modifier = Modifier
                .weight(1f)
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(DarkSurfaceVariant)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(animatedLevel.coerceAtLeast(0.02f))
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .alpha(if (isActive) 1f else 0.3f)
                    .background(barColor)
            )
        }
    }
}

/**
 * 音频状态面板 - 组合显示发送/接收电平、连接状态、调试计数器
 */
@Composable
fun AudioStatusPanel(
    sendLevel: Float,
    recvLevel: Float,
    sendAudioCount: Long,
    recvAudioCount: Long,
    hbSendCount: Long,
    hbRecvCount: Long,
    isConnected: Boolean,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(DarkSurfaceVariant)
            .padding(12.dp)
    ) {
        // 音频电平指示条
        AudioLevelBar(
            level = sendLevel,
            label = "发送",
            barColor = Green700
        )

        Spacer(modifier = Modifier.height(6.dp))

        AudioLevelBar(
            level = recvLevel,
            label = "接收",
            barColor = MemberSpeaking
        )

        Spacer(modifier = Modifier.height(8.dp))

        // 连接状态
        Row(
            verticalAlignment = Alignment.CenterVertically
        ) {
            Canvas(
                modifier = Modifier.size(8.dp)
            ) {
                drawCircle(
                    color = if (isConnected) Green700 else ErrorRed,
                    radius = size.minDimension / 2f,
                    center = Offset(size.width / 2f, size.height / 2f)
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (isConnected) "已连接" else "连接断开",
                style = MaterialTheme.typography.bodySmall,
                color = if (isConnected) Green700 else ErrorRed
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        // 调试计数器
        Text(
            text = "音频帧 发:${sendAudioCount} 收:${recvAudioCount} | 心跳 发:${hbSendCount} 收:${hbRecvCount}",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )
    }
}