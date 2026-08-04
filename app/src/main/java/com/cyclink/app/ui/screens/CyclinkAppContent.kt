package com.cyclink.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.cyclink.app.ui.theme.Green700

/**
 * 骑行畅聊主界面 - 状态机路由
 * 根据当前状态显示不同的界面：权限请求 / 首页 / 创建队伍 / 加入队伍 / 骑行中
 */
enum class Screen {
    HOME, CREATE_TEAM, JOIN_TEAM, RIDING
}

@Composable
fun CyclinkAppContent(
    hasPermissions: Boolean,
    onRequestPermissions: () -> Unit
) {
    if (!hasPermissions) {
        PermissionScreen(onRequestPermissions = onRequestPermissions)
    } else {
        HomeScreen()
    }
}