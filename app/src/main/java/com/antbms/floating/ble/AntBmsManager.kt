package com.antbms.floating.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import com.antbms.floating.model.BmsData
import com.antbms.floating.model.ConnectionState
import com.antbms.floating.model.ScannedDevice
import com.antbms.floating.protocol.AntBmsProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import kotlin.math.roundToInt

/**
 * 蚂蚁保护板蓝牙连接管理器 (单例)
 * 支持 BLE GATT (7E A1 / 旧版透传) 与 Classic SPP (AA 55 AA FF)
 */
@SuppressLint("MissingPermission")
class AntBmsManager private constructor(private val appContext: Context) {

    companion object {
        private const val PREFS_NAME = "ant_bms_prefs"
        private const val KEY_LAST_ADDR = "last_device_address"
        private const val KEY_LAST_NAME = "last_device_name"
        private const val KEY_LAST_SPP = "last_device_spp"
        private const val KEY_INVERT_CURRENT = "invert_current"
        private const val KEY_POLL_MS = "poll_interval_ms"

        @Volatile
        private var instance: AntBmsManager? = null

        fun getInstance(context: Context): AntBmsManager {
            return instance ?: synchronized(this) {
                instance ?: AntBmsManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val btAdapter: BluetoothAdapter? get() = btManager.adapter

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _bmsData = MutableStateFlow<BmsData?>(null)
    val bmsData: StateFlow<BmsData?> = _bmsData.asStateFlow()

    private val _scannedDevices = MutableStateFlow<List<ScannedDevice>>(emptyList())
    val scannedDevices: StateFlow<List<ScannedDevice>> = _scannedDevices.asStateFlow()

    private val reassembler = AntBmsProtocol.FrameReassembler()
    private val discoveredMap = linkedMapOf<String, ScannedDevice>()

    private var scanCallback: ScanCallback? = null
    private var scanJob: Job? = null
    private var pollJob: Job? = null
    private var reconnectJob: Job? = null
    private var demoJob: Job? = null

    private var bluetoothGatt: BluetoothGatt? = null
    private var rwCharacteristic: BluetoothGattCharacteristic? = null
    private var sppSocket: BluetoothSocket? = null

    private var targetAddress: String? = null
    private var targetName: String? = null
    private var targetIsSpp: Boolean = false
    private var manualDisconnect = false
    private var framesReceivedCount = 0

    var invertCurrent: Boolean
        get() = prefs.getBoolean(KEY_INVERT_CURRENT, false)
        set(value) = prefs.edit().putBoolean(KEY_INVERT_CURRENT, value).apply()

    var pollIntervalMs: Long
        get() = prefs.getLong(KEY_POLL_MS, 1000L)
        set(value) = prefs.edit().putLong(KEY_POLL_MS, value.coerceIn(500L, 5000L)).apply()

    fun getLastDevice(): Triple<String, String, Boolean>? {
        val addr = prefs.getString(KEY_LAST_ADDR, null) ?: return null
        val name = prefs.getString(KEY_LAST_NAME, "ANT-BMS") ?: "ANT-BMS"
        val spp = prefs.getBoolean(KEY_LAST_SPP, false)
        return Triple(addr, name, spp)
    }

    fun startScan(showAllDevices: Boolean = false) {
        val adapter = btAdapter
        if (adapter == null || !adapter.isEnabled) {
            _connectionState.value = ConnectionState.Error("蓝牙未开启，请先打开手机/车机蓝牙")
            return
        }

        stopScan()
        discoveredMap.clear()

        // 先加入已配对的经典蓝牙设备 (老款 AA 55 蚂蚁保护板常用)
        try {
            adapter.bondedDevices?.forEach { dev ->
                val name = dev.name ?: return@forEach
                if (showAllDevices || isAntDeviceName(name)) {
                    discoveredMap[dev.address] = ScannedDevice(
                        name = "$name (已配对SPP)",
                        address = dev.address,
                        rssi = -50,
                        isClassicSpp = true
                    )
                }
            }
            _scannedDevices.value = discoveredMap.values.toList()
        } catch (_: SecurityException) {
        }

        val scanner = adapter.bluetoothLeScanner ?: run {
            _connectionState.value = ConnectionState.Error("当前设备不支持 BLE 扫描")
            return
        }

        _connectionState.value = ConnectionState.Scanning()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val name = dev.name ?: result.scanRecord?.deviceName ?: return
                if (!showAllDevices && !isAntDeviceName(name)) return

                discoveredMap[dev.address] = ScannedDevice(
                    name = name,
                    address = dev.address,
                    rssi = result.rssi,
                    isClassicSpp = false
                )
                _scannedDevices.value = discoveredMap.values.sortedByDescending { it.rssi }
            }

            override fun onScanFailed(errorCode: Int) {
                _connectionState.value = ConnectionState.Error("BLE 扫描失败 (错误码: $errorCode)")
            }
        }
        scanCallback = cb

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(null, settings, cb)

        scanJob = scope.launch {
            delay(12_000)
            stopScan()
            if (_connectionState.value is ConnectionState.Scanning) {
                _connectionState.value = ConnectionState.Disconnected
            }
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        val cb = scanCallback ?: return
        scanCallback = null
        try {
            btAdapter?.bluetoothLeScanner?.stopScan(cb)
        } catch (_: Exception) {
        }
    }

    fun connect(address: String, name: String, isClassicSpp: Boolean = false) {
        stopScan()
        stopDemoMode()
        manualDisconnect = false
        targetAddress = address
        targetName = name
        targetIsSpp = isClassicSpp

        prefs.edit()
            .putString(KEY_LAST_ADDR, address)
            .putString(KEY_LAST_NAME, name)
            .putBoolean(KEY_LAST_SPP, isClassicSpp)
            .apply()

        closeConnectionsOnly()
        reassembler.clear()
        framesReceivedCount = 0

        _connectionState.value = ConnectionState.Connecting(name, address)

        if (isClassicSpp) {
            connectClassicSpp(address, name)
        } else {
            connectBle(address, name)
        }
    }

    fun reconnectLast(): Boolean {
        val last = getLastDevice() ?: return false
        connect(last.first, last.second, last.third)
        return true
    }

    fun disconnect() {
        manualDisconnect = true
        stopScan()
        stopDemoMode()
        reconnectJob?.cancel()
        closeConnectionsOnly()
        _connectionState.value = ConnectionState.Disconnected
    }

    fun startDemoMode() {
        stopScan()
        manualDisconnect = true
        reconnectJob?.cancel()
        closeConnectionsOnly()
        _connectionState.value = ConnectionState.Connected("ANT-BLE16S (模拟演示)", "00:11:22:33:44:55", isDemo = true)

        demoJob = scope.launch {
            var tick = 0
            var soc = 78
            while (isActive) {
                tick++
                if (tick % 20 == 0) {
                    soc = if (soc > 18) soc - 1 else 85
                }
                val baseCell = 3260 + ((soc - 50) * 2)
                val cells = (0 until 16).map { idx ->
                    baseCell + ((idx * 7 + tick) % 18) - 8
                }
                val maxMv = cells.max()
                val minMv = cells.min()
                val maxIdx = cells.indexOf(maxMv) + 1
                val minIdx = cells.indexOf(minMv) + 1
                val avgMv = cells.average().roundToInt()
                val totalV = cells.sum() / 1000.0
                // 模拟驾驶加速/能量回收电流波动
                val rawCurrent = when (tick % 12) {
                    in 0..6 -> -(24.5 + (tick % 5) * 6.2) // 加速放电
                    in 7..9 -> -(8.2 + (tick % 3) * 1.5)  // 巡航
                    else -> 12.8                          // 滑行动能回收
                }
                val current = if (invertCurrent) -rawCurrent else rawCurrent
                val power = (totalV * current).roundToInt()

                _bmsData.value = BmsData(
                    totalVoltage = totalV,
                    current = current,
                    powerWatts = power,
                    soc = soc,
                    soh = 98,
                    cellCount = 16,
                    cellVoltagesMv = cells,
                    maxCellMv = maxMv,
                    maxCellIndex = maxIdx,
                    minCellMv = minMv,
                    minCellIndex = minIdx,
                    deltaMv = maxMv - minMv,
                    avgCellMv = avgMv,
                    temperaturesC = listOf(28, 29, 27, 30),
                    mosTempC = 36 + (tick % 4),
                    balancerTempC = 31,
                    chargeMosOn = true,
                    dischargeMosOn = true,
                    balancerStatus = if (maxMv - minMv > 15) 4 else 0,
                    totalCapacityAh = 105.0,
                    remainingCapacityAh = 105.0 * soc / 100.0,
                    cycleCapacityAh = 2450.5,
                    uptimeSeconds = 86400L + tick,
                    protocolName = "DEMO"
                )
                delay(1000)
            }
        }
    }

    fun stopDemoMode() {
        demoJob?.cancel()
        demoJob = null
    }

    private fun connectBle(address: String, name: String) {
        val device = try {
            btAdapter?.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (device == null) {
            _connectionState.value = ConnectionState.Error("无效的蓝牙地址: $address")
            return
        }

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    gatt.requestMtu(247)
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    pollJob?.cancel()
                    rwCharacteristic = null
                    try {
                        gatt.close()
                    } catch (_: Exception) {
                    }
                    if (bluetoothGatt === gatt) {
                        bluetoothGatt = null
                    }
                    if (!manualDisconnect) {
                        _connectionState.value = ConnectionState.Error("连接已断开，准备自动重连...")
                        scheduleAutoReconnect()
                    } else {
                        _connectionState.value = ConnectionState.Disconnected
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    _connectionState.value = ConnectionState.Error("GATT 服务发现失败 ($status)")
                    return
                }
                val service = gatt.getService(AntBmsProtocol.SERVICE_UUID)
                val char = service?.getCharacteristic(AntBmsProtocol.CHAR_UUID)
                if (char == null) {
                    _connectionState.value = ConnectionState.Error("未找到 FFE0/FFE1 特征值，请确认是否为蚂蚁保护板")
                    return
                }
                rwCharacteristic = char
                gatt.setCharacteristicNotification(char, true)

                val cccd = char.getDescriptor(AntBmsProtocol.CCCD_UUID)
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(cccd)
                    }
                } else {
                    _connectionState.value = ConnectionState.Connected(name, address)
                    startBlePolling()
                }
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int
            ) {
                _connectionState.value = ConnectionState.Connected(name, address)
                startBlePolling()
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                @Suppress("DEPRECATION")
                val value = characteristic.value ?: return
                handleIncomingBytes(value)
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                handleIncomingBytes(value)
            }
        }

        bluetoothGatt = device.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun startBlePolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var pollCount = 0
            while (isActive) {
                val gatt = bluetoothGatt ?: break
                val char = rwCharacteristic ?: break

                // 默认发新版 7E A1 指令；若连续 4 次未收到帧，则交替发送旧版 5A 5A 指令兼容老款 BLE 模块
                val cmd = if (framesReceivedCount == 0 && pollCount >= 4 && pollCount % 2 == 1) {
                    AntBmsProtocol.CMD_LEGACY_READ_REALTIME
                } else {
                    AntBmsProtocol.CMD_NEW_READ_REALTIME
                }

                writeBleCharacteristic(gatt, char, cmd)
                pollCount++
                delay(pollIntervalMs)
            }
        }
    }

    private fun writeBleCharacteristic(
        gatt: BluetoothGatt,
        char: BluetoothGattCharacteristic,
        data: ByteArray
    ) {
        try {
            val writeType = if ((char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(char, data, writeType)
            } else {
                @Suppress("DEPRECATION")
                char.writeType = writeType
                @Suppress("DEPRECATION")
                char.value = data
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(char)
            }
        } catch (_: Exception) {
        }
    }

    private fun connectClassicSpp(address: String, name: String) {
        pollJob?.cancel()
        pollJob = scope.launch {
            try {
                val device = btAdapter?.getRemoteDevice(address)
                    ?: throw IOException("无效蓝牙地址")
                val socket = device.createRfcommSocketToServiceRecord(AntBmsProtocol.SPP_UUID)
                sppSocket = socket
                socket.connect()

                _connectionState.value = ConnectionState.Connected(name, address)
                val input = socket.inputStream
                val output = socket.outputStream

                // 启动读线程
                val readerJob = launch {
                    val buf = ByteArray(512)
                    while (isActive) {
                        val len = input.read(buf)
                        if (len > 0) {
                            handleIncomingBytes(buf.copyOfRange(0, len))
                        } else if (len < 0) {
                            break
                        }
                    }
                }

                while (isActive && socket.isConnected) {
                    output.write(AntBmsProtocol.CMD_LEGACY_READ_REALTIME)
                    output.flush()
                    delay(pollIntervalMs)
                }
                readerJob.cancel()
            } catch (e: Exception) {
                if (!manualDisconnect) {
                    _connectionState.value = ConnectionState.Error("SPP连接失败: ${e.message}")
                    scheduleAutoReconnect()
                }
            }
        }
    }

    private fun handleIncomingBytes(chunk: ByteArray) {
        val frames = reassembler.push(chunk)
        for (rawData in frames) {
            framesReceivedCount++
            val finalData = if (invertCurrent) {
                rawData.copy(
                    current = -rawData.current,
                    powerWatts = -rawData.powerWatts
                )
            } else {
                rawData
            }
            _bmsData.value = finalData
        }
    }

    private fun scheduleAutoReconnect() {
        if (manualDisconnect) return
        val addr = targetAddress ?: return
        val name = targetName ?: "ANT-BMS"
        val spp = targetIsSpp
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(3500)
            if (!manualDisconnect && _connectionState.value !is ConnectionState.Connected) {
                connect(addr, name, spp)
            }
        }
    }

    private fun closeConnectionsOnly() {
        pollJob?.cancel()
        pollJob = null
        rwCharacteristic = null
        try {
            bluetoothGatt?.disconnect()
            bluetoothGatt?.close()
        } catch (_: Exception) {
        }
        bluetoothGatt = null

        try {
            sppSocket?.close()
        } catch (_: Exception) {
        }
        sppSocket = null
    }

    private fun isAntDeviceName(name: String): Boolean {
        val upper = name.uppercase()
        return upper.contains("ANT") || upper.contains("BMS")
    }
}
