package com.cyclink.app

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.cyclink.app.ui.screens.CyclinkAppContent
import com.cyclink.app.ui.theme.CyclinkTheme

class MainActivity : ComponentActivity() {

    private var hasPermissions by mutableStateOf(false)

    private val requiredPermissions = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.BLUETOOTH_CONNECT)
        add(Manifest.permission.BLUETOOTH_SCAN)
        // Android 14+ BLE 广播需要运行时权限
        add(Manifest.permission.BLUETOOTH_ADVERTISE)
        add(Manifest.permission.NEARBY_WIFI_DEVICES)
        // MIUI 等国内 ROM 还需要精确定位权限才能使用 Wi-Fi Aware
        add(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasPermissions = results.values.all { it }
        if (!hasPermissions) {
            Toast.makeText(this, R.string.permission_required, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 通话音量流，物理音量键控制通话/蓝牙 SCO 音量
        volumeControlStream = AudioManager.STREAM_VOICE_CALL

        // 检查设备兼容性
        if (!isDeviceSupported()) {
            Toast.makeText(this, R.string.unsupported_device, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        checkPermissions()

        setContent {
            CyclinkTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    CyclinkAppContent(
                        hasPermissions = hasPermissions,
                        onRequestPermissions = { permissionLauncher.launch(requiredPermissions.toTypedArray()) }
                    )
                }
            }
        }
    }

    private fun checkPermissions() {
        hasPermissions = requiredPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun isDeviceSupported(): Boolean {
        // 检查 Android 14+
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return false
        }
        // 检查蓝牙 LE Audio 支持
        val pm = packageManager
        if (!pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            return false
        }
        return true
    }
}