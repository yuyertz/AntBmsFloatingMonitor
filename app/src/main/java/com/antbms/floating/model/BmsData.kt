package com.antbms.floating.model

/**
 * 蚂蚁保护板 (ANT BMS) 实时电池数据模型
 */
data class BmsData(
    val totalVoltage: Double = 0.0,         // 总电压 (V)
    val current: Double = 0.0,              // 电流 (A), 正值充电/负值放电 (部分固件符号相反，UI可切换)
    val powerWatts: Int = 0,                // 实时功率 (W)
    val soc: Int = 0,                       // 剩余电量百分比 (%)
    val soh: Int = 100,                     // 健康度 (%)
    val cellCount: Int = 0,                 // 电芯串数
    val cellVoltagesMv: List<Int> = emptyList(), // 各串电芯电压 (mV)
    val maxCellMv: Int = 0,                 // 最高单体电压 (mV)
    val maxCellIndex: Int = 0,              // 最高单体串号 (1-based)
    val minCellMv: Int = 0,                 // 最低单体电压 (mV)
    val minCellIndex: Int = 0,              // 最低单体串号 (1-based)
    val deltaMv: Int = 0,                   // 最大压差 (mV)
    val avgCellMv: Int = 0,                 // 平均单体电压 (mV)
    val temperaturesC: List<Int> = emptyList(), // 电芯温度探头 (°C)
    val mosTempC: Int = 0,                  // MOS管温度 (°C)
    val balancerTempC: Int = 0,             // 均衡电路温度 (°C)
    val chargeMosOn: Boolean = false,       // 充电MOS状态
    val dischargeMosOn: Boolean = false,    // 放电MOS状态
    val balancerStatus: Int = 0,            // 均衡状态码 (0=关闭, >0=均衡中)
    val totalCapacityAh: Double = 0.0,      // 标称总容量 (Ah)
    val remainingCapacityAh: Double = 0.0,  // 剩余容量 (Ah)
    val cycleCapacityAh: Double = 0.0,      // 累计循环容量 (Ah)
    val uptimeSeconds: Long = 0L,           // 保护板累计运行时间 (s)
    val protocolName: String = "",          // 协议版本 ("7E A1" 或 "AA 55")
    val lastUpdatedMs: Long = System.currentTimeMillis()
) {
    val maxCellTempC: Int
        get() = (temperaturesC + mosTempC).maxOrNull() ?: 0

    val isHighTempAlert: Boolean
        get() = maxCellTempC >= 55

    val isLowSocAlert: Boolean
        get() = soc in 1..20

    val isHighDeltaAlert: Boolean
        get() = deltaMv >= 80
}

sealed class ConnectionState {
    data object Disconnected : ConnectionState()
    data class Scanning(val message: String = "正在扫描蚂蚁保护板...") : ConnectionState()
    data class Connecting(val deviceName: String, val address: String) : ConnectionState()
    data class Connected(val deviceName: String, val address: String, val isDemo: Boolean = false) : ConnectionState()
    data class Error(val message: String) : ConnectionState()
}

data class ScannedDevice(
    val name: String,
    val address: String,
    val rssi: Int,
    val isClassicSpp: Boolean = false
)
