# 骑行畅聊 (Cyclink)

摩托车无网即时通讯软件。通过 Wi-Fi Direct + TCP Socket 在无手机信号覆盖的骑行场景下实现双向语音通话。

## 特性

- **无网通话**: 不依赖蜂窝网络或互联网，纯本地 P2P 通信
- **自动组网**: BLE 发现队友 + PIN 码配对，定向连接 GO，Wi-Fi Direct 建立音频通道
- **常开通话**: 入网即通话，全程免按键操作
- **自动重连**: 超出距离断开后回到范围内自动恢复连接
- **后台保活**: 前台 Service + WakeLock，息屏通话不中断

## 技术栈

| 组件 | 方案 |
|------|------|
| 语言 | Kotlin |
| UI | Jetpack Compose + Material3 |
| 设备发现 | BLE 广播/扫描 (全机型) + Wi-Fi Aware (可选) |
| 音频传输 | Wi-Fi Direct P2P + TCP Socket (自定义帧协议) |
| 音频处理 | AudioRecord/AudioTrack + 自研混音器 |
| 保活 | 前台 Service + Partial WakeLock |
| 最低系统 | Android 14 (API 34) |
| 编译 SDK | Android 36 (API 36) |

## 快速开始

### 环境要求

- Android Studio (任意版本)
- Android SDK 36 + Build Tools 36.1.0
- JDK 21 (Android Studio 内置 JBR)

### 构建

```bash
./gradlew assembleDebug
```

APK 输出: `app/build/outputs/apk/debug/骑行畅聊-Debug-v1.0.0.apk`

### 安装

```bash
adb install -t -r app/build/outputs/apk/debug/骑行畅聊-Debug-v1.0.0.apk
```

### 调试

```bash
adb logcat | grep -E "Cyclink|电平|AudioSocket|WifiDirect"
```

## 架构

```
┌─ UI 层 ────────────────────────────────────┐
│  Jetpack Compose (HomeScreen / Permission)  │
├─ 业务层 ────────────────────────────────────┤
│  GroupManager (组网) / MeshManager (发现)   │
├─ 传输层 ────────────────────────────────────┤
│  Wi-Fi Direct + TCP 帧协议 / BLE 发现       │
├─ 音频管线层 ────────────────────────────────┤
│  AudioRecord → RMS 检测 → Socket 发送       │
│  Socket 接收 → 混音器 → AudioTrack 播放     │
└─────────────────────────────────────────────┘
```

## 项目结构

```
app/src/main/java/com/cyclink/app/
├── CyclinkApp.kt                # Application
├── MainActivity.kt              # 权限检查 + UI 入口
├── audio/
│   ├── AudioPipeline.kt         # 采集/播放管线
│   ├── AudioMixer.kt            # 多路 PCM 混音
│   └── WebRtcAudioProcessor.kt  # VAD/NS (占位)
├── bluetooth/
│   ├── LeAudioManager.kt        # LE Audio (不可用)
│   └── HelmetHfpManager.kt      # 头盔 HFP (占位)
├── group/
│   ├── GroupManager.kt          # 组网流程编排
│   └── LeaderElection.kt        # Leader 选举
├── mesh/
│   ├── MeshManager.kt           # 发现+连接协调
│   ├── BleDiscoveryManager.kt   # BLE 发现
│   ├── WifiAwareManager.kt      # NAN 发现 (不可用)
│   └── RoutingTable.kt          # 路由表 (占位)
├── trans/
│   ├── WifiDirectManager.kt     # Wi-Fi Direct P2P
│   └── AudioSocketBridge.kt     # TCP 帧协议
├── service/
│   └── CyclinkForegroundService.kt  # 前台 Service
└── ui/
    ├── theme/                   # 深色主题 - 骑行绿
    ├── components/
    │   └── AudioStatusIndicator.kt  # 音频电平指示
    └── screens/
        ├── PermissionScreen.kt  # 权限请求页
        ├── HomeScreen.kt        # 首页 (创建/加入)
        └── CyclinkAppContent.kt # 状态机路由
```

## 文档

- [技术架构文档](骑行畅聊.md)
- [开发进度](开发进度.md)
