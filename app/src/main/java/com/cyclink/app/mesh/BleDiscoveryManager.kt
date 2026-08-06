package com.cyclink.app.mesh

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import timber.log.Timber
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * BLE 发现管理器 - Wi-Fi Aware 不可用时的降级方案
 *
 * 通过 BLE 广播/扫描进行邻居发现，全机型可用
 * 使用自定义 Service UUID 携带 PIN 码信息
 */
class BleDiscoveryManager(private val context: Context) {

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    private val bleScanner: BluetoothLeScanner? = bluetoothAdapter?.bluetoothLeScanner
    private val bleAdvertiser: BluetoothLeAdvertiser? = bluetoothAdapter?.bluetoothLeAdvertiser

    private var isActive = false
    private var listener: BleDiscoveryListener? = null
    private var targetPin: String = ""

    private val handler = Handler(Looper.getMainLooper())

    companion object {
        // Cyclink BLE 服务 UUID
        private val SERVICE_UUID = ParcelUuid(UUID.fromString("0000cccc-0000-1000-8000-00805f9b34fb"))
        private const val SCAN_TIMEOUT_MS = 30000L
    }

    interface BleDiscoveryListener {
        fun onPeerDiscovered(deviceAddress: String, pin: String, wifiP2pMac: String? = null)
        fun onError(error: String)
    }

    fun setListener(listener: BleDiscoveryListener?) {
        this.listener = listener
    }

    /**
     * 开始 BLE 广播（Leader 端），包含 PIN 和 Wi-Fi P2P MAC
     * 格式: 6 bytes PIN(ASCII) + 6 bytes WiFiMac(raw)
     */
    fun startAdvertising(pin: String, wifiP2pMac: ByteArray = ByteArray(0)) {
        if (bleAdvertiser == null) {
            listener?.onError("BLE 广播不可用")
            return
        }

        targetPin = pin
        val pinBytes = pin.toByteArray(StandardCharsets.UTF_8)
        val serviceData = if (wifiP2pMac.size == 6) {
            pinBytes + wifiP2pMac
        } else {
            pinBytes
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(SERVICE_UUID)
            .addServiceData(SERVICE_UUID, serviceData)
            .build()

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                Timber.d("BLE 广播已开始")
                isActive = true
            }

            override fun onStartFailure(errorCode: Int) {
                Timber.e("BLE 广播启动失败: $errorCode")
                listener?.onError("BLE 广播启动失败: $errorCode")
            }
        }

        bleAdvertiser?.startAdvertising(settings, data, callback)
    }

    /**
     * 开始 BLE 扫描（Member 端）
     */
    fun startScanning(pin: String) {
        if (bleScanner == null) {
            listener?.onError("BLE 扫描不可用")
            return
        }

        targetPin = pin

        // 不使用 Service UUID 硬件过滤（部分设备不支持），改为在回调中手动过滤
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        bleScanner?.startScan(emptyList(), settings, scanCallback)
        isActive = true
        Timber.d("BLE 扫描已启动 (无过滤，全量扫描)")

        // 设置扫描超时
        handler.postDelayed({ stopScanning() }, SCAN_TIMEOUT_MS)
    }

    private fun stopScanning() {
        try {
            bleScanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            Timber.e(e, "停止 BLE 扫描失败")
        }
    }

    /**
     * 重启 BLE 广播，附加 Wi-Fi P2P MAC
     */
    fun updateAdvertisingWithMac(wifiP2pMac: ByteArray) {
        try {
            bleAdvertiser?.stopAdvertising(advertiseCallback)
        } catch (e: Exception) {
            Timber.e(e, "停止旧 BLE 广播失败")
        }
        startAdvertising(targetPin, wifiP2pMac)
    }

    /**
     * 仅停止 BLE 扫描（保留广播，Wi-Fi Direct 启动前释放射频）
     */
    fun stopScanningOnly() {
        try {
            bleScanner?.stopScan(scanCallback)
            Timber.d("BLE 扫描已停止")
        } catch (e: Exception) {
            Timber.e(e, "停止 BLE 扫描失败")
        }
    }

    /**
     * 停止
     */
    fun stop() {
        if (isActive) {
            try {
                bleAdvertiser?.stopAdvertising(advertiseCallback)
                bleScanner?.stopScan(scanCallback)
            } catch (e: Exception) {
                Timber.e(e, "停止 BLE 失败")
            }
            isActive = false
        }
    }

    // 需要保持引用以避免 GC
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val scanRecord = result.scanRecord ?: return
            val rawData = scanRecord.serviceData[SERVICE_UUID] ?: return
            if (rawData.size < 6) return

            // 前 6 字节: PIN (ASCII)
            val discoveredPin = String(rawData, 0, 6, StandardCharsets.UTF_8)
            // 后 6 字节: Wi-Fi P2P MAC (raw bytes, 如果有的话)
            val wifiP2pMac = if (rawData.size >= 12) {
                bytesToMac(rawData.copyOfRange(6, 12))
            } else null

            val pinMatch = discoveredPin == targetPin
            Timber.d("BLE 扫描结果: ${result.device.address}, discovered=$discoveredPin, target=$targetPin, match=$pinMatch, wifiMac=$wifiP2pMac")

            if (pinMatch) {
                Timber.d("PIN 匹配，回调 listener...")
                listener?.onPeerDiscovered(result.device.address, discoveredPin, wifiP2pMac)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Timber.e("BLE 扫描失败: $errorCode")
            listener?.onError("BLE 扫描失败: $errorCode")
        }
    }

    private fun bytesToMac(bytes: ByteArray): String {
        return bytes.joinToString(":") { "%02x".format(it) }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            Timber.d("BLE 广播已开始")
            isActive = true
        }

        override fun onStartFailure(errorCode: Int) {
            Timber.e("BLE 广播启动失败: $errorCode")
            listener?.onError("BLE 广播启动失败: $errorCode")
        }
    }
}