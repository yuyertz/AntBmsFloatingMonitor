package com.antbms.floating.protocol

import com.antbms.floating.model.BmsData
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * 蚂蚁保护板 (ANT BMS) 蓝牙协议编解码器
 * 支持:
 * 1. 新版 BLE 7E A1 协议 (ANT-BLE..., ANT@...)
 * 2. 老版 AA 55 AA FF 协议 (经典蓝牙SPP / 旧款BLE透传)
 */
object AntBmsProtocol {

    // BLE GATT UUIDs (新版及部分旧版透传)
    val SERVICE_UUID: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
    val CHAR_UUID: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // Classic Bluetooth SPP UUID
    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")

    // 新版 7E A1 轮询实时数据指令 (10 bytes): 7E A1 01 00 00 BE 18 55 AA 55
    val CMD_NEW_READ_REALTIME: ByteArray = byteArrayOf(
        0x7E.toByte(), 0xA1.toByte(), 0x01, 0x00, 0x00,
        0xBE.toByte(), 0x18, 0x55, 0xAA.toByte(), 0x55
    )

    // 老版 AA 55 轮询实时数据指令 (6 bytes): 5A 5A 00 00 00 00 (或 DB DB 00 00 00 00)
    val CMD_LEGACY_READ_REALTIME: ByteArray = byteArrayOf(
        0x5A, 0x5A, 0x00, 0x00, 0x00, 0x00
    )

    /**
     * 标准 CRC-16/MODBUS 校验 (多项式 0xA001, 初值 0xFFFF)
     */
    fun crc16Modbus(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0xFFFF
        for (i in offset until (offset + length)) {
            crc = crc xor (data[i].toInt() and 0xFF)
            for (bit in 0 until 8) {
                crc = if ((crc and 1) != 0) {
                    (crc ushr 1) xor 0xA001
                } else {
                    crc ushr 1
                }
            }
        }
        return crc and 0xFFFF
    }

    /**
     * 解析新版 7E A1 实时状态帧 (帧类型 0x11)
     */
    fun decodeNewFrame(frame: ByteArray): BmsData? {
        if (frame.size < 90) return null
        if ((frame[0].toInt() and 0xFF) != 0x7E || (frame[1].toInt() and 0xFF) != 0xA1) return null
        if ((frame[2].toInt() and 0xFF) != 0x11) return null
        if ((frame[frame.size - 2].toInt() and 0xFF) != 0xAA ||
            (frame[frame.size - 1].toInt() and 0xFF) != 0x55
        ) return null

        // 校验 CRC (从 index 1 到倒数第 5 字节)
        val expectedCrc = u16Le(frame, frame.size - 4)
        val actualCrc = crc16Modbus(frame, 1, frame.size - 5)
        if (expectedCrc != actualCrc) {
            // 部分固件可能存在差异，若长度满足仍可尝试容错，但标准硬件均匹配
            // 这里严格校验避免脏包
            return null
        }

        val numTemps = frame[8].toInt() and 0xFF
        val numCells = frame[9].toInt() and 0xFF
        if (numCells <= 0 || numCells > 48) return null

        val cellsStart = 34
        val tempsStart = cellsStart + numCells * 2
        val totalTemps = numTemps + 2 // 电芯温度 + MOS温度 + 均衡温度
        val infoStart = tempsStart + totalTemps * 2
        if (frame.size < infoStart + 44) return null

        val cellVoltages = ArrayList<Int>(numCells)
        for (i in 0 until numCells) {
            cellVoltages.add(u16Le(frame, cellsStart + i * 2))
        }

        val cellTemps = ArrayList<Int>(numTemps)
        for (i in 0 until numTemps) {
            cellTemps.add(i16Le(frame, tempsStart + i * 2))
        }
        val mosTemp = i16Le(frame, tempsStart + numTemps * 2)
        val balancerTemp = i16Le(frame, tempsStart + (numTemps + 1) * 2)

        val totalVoltage = u16Le(frame, infoStart) * 0.01
        val current = i16Le(frame, infoStart + 2) * 0.1
        val soc = u16Le(frame, infoStart + 4).coerceIn(0, 100)
        val soh = u16Le(frame, infoStart + 6).coerceIn(0, 100)
        val chgMos = (frame[infoStart + 8].toInt() and 0xFF) == 1
        val dsgMos = (frame[infoStart + 9].toInt() and 0xFF) == 1
        val balStat = frame[infoStart + 10].toInt() and 0xFF

        val totalCapAh = u32Le(frame, infoStart + 12) * 1e-6
        val remCapAh = u32Le(frame, infoStart + 16) * 1e-6
        val cycleCapAh = u32Le(frame, infoStart + 20) * 1e-3
        val powerWatts = i32Le(frame, infoStart + 24)
        val uptimeSec = u32Le(frame, infoStart + 28)

        // 统计最高/最低/压差/平均单体电压
        var maxMv = Int.MIN_VALUE
        var maxIdx = 1
        var minMv = Int.MAX_VALUE
        var minIdx = 1
        var sumMv = 0L
        cellVoltages.forEachIndexed { idx, mv ->
            sumMv += mv
            if (mv > maxMv) {
                maxMv = mv
                maxIdx = idx + 1
            }
            if (mv < minMv) {
                minMv = mv
                minIdx = idx + 1
            }
        }
        val avgMv = if (numCells > 0) (sumMv / numCells).toInt() else 0
        val deltaMv = if (maxMv >= minMv) maxMv - minMv else 0

        return BmsData(
            totalVoltage = totalVoltage,
            current = current,
            powerWatts = powerWatts,
            soc = soc,
            soh = soh,
            cellCount = numCells,
            cellVoltagesMv = cellVoltages,
            maxCellMv = maxMv,
            maxCellIndex = maxIdx,
            minCellMv = minMv,
            minCellIndex = minIdx,
            deltaMv = deltaMv,
            avgCellMv = avgMv,
            temperaturesC = cellTemps,
            mosTempC = mosTemp,
            balancerTempC = balancerTemp,
            chargeMosOn = chgMos,
            dischargeMosOn = dsgMos,
            balancerStatus = balStat,
            totalCapacityAh = totalCapAh,
            remainingCapacityAh = remCapAh,
            cycleCapacityAh = cycleCapAh,
            uptimeSeconds = uptimeSec,
            protocolName = "7E A1"
        )
    }

    /**
     * 解析老版 AA 55 AA FF 140字节实时状态帧 (Big-Endian)
     */
    fun decodeLegacyFrame(frame: ByteArray): BmsData? {
        if (frame.size != 140) return null
        if ((frame[0].toInt() and 0xFF) != 0xAA ||
            (frame[1].toInt() and 0xFF) != 0x55 ||
            (frame[2].toInt() and 0xFF) != 0xAA ||
            (frame[3].toInt() and 0xFF) != 0xFF
        ) return null

        // 校验和: byte[4..137] 累加等于 u16Be(frame, 138)
        var sum = 0
        for (i in 4 until 138) {
            sum += (frame[i].toInt() and 0xFF)
        }
        val expectedChecksum = u16Be(frame, 138)
        if ((sum and 0xFFFF) != expectedChecksum) return null

        val cellCount = (frame[123].toInt() and 0xFF).coerceIn(1, 32)
        val cellVoltages = ArrayList<Int>(cellCount)
        for (i in 0 until cellCount) {
            cellVoltages.add(u16Be(frame, 6 + i * 2))
        }

        val totalVoltage = u16Be(frame, 4) * 0.1
        val current = i32Be(frame, 70) * 0.1
        val soc = (frame[74].toInt() and 0xFF).coerceIn(0, 100)
        val totalCapAh = u32Be(frame, 75) * 1e-6
        val remCapAh = u32Be(frame, 79) * 1e-6
        val cycleCapAh = u32Be(frame, 83) * 1e-3
        val uptimeSec = u32Be(frame, 87)

        val temps = listOf(
            i16Be(frame, 91),
            i16Be(frame, 93),
            i16Be(frame, 95),
            i16Be(frame, 97),
            i16Be(frame, 99),
            i16Be(frame, 101)
        )
        val chgMos = (frame[103].toInt() and 0xFF) == 1
        val dsgMos = (frame[104].toInt() and 0xFF) == 1
        val balStat = frame[105].toInt() and 0xFF
        val powerWatts = i32Be(frame, 111)

        val maxIdx = frame[115].toInt() and 0xFF
        val maxMv = u16Be(frame, 116)
        val minIdx = frame[118].toInt() and 0xFF
        val minMv = u16Be(frame, 119)
        val avgMv = u16Be(frame, 121)

        return BmsData(
            totalVoltage = totalVoltage,
            current = current,
            powerWatts = powerWatts,
            soc = soc,
            soh = 100,
            cellCount = cellCount,
            cellVoltagesMv = cellVoltages,
            maxCellMv = maxMv,
            maxCellIndex = maxIdx,
            minCellMv = minMv,
            minCellIndex = minIdx,
            deltaMv = (maxMv - minMv).coerceAtLeast(0),
            avgCellMv = avgMv,
            temperaturesC = temps.drop(2),
            mosTempC = temps.getOrElse(0) { 0 },
            balancerTempC = temps.getOrElse(1) { 0 },
            chargeMosOn = chgMos,
            dischargeMosOn = dsgMos,
            balancerStatus = balStat,
            totalCapacityAh = totalCapAh,
            remainingCapacityAh = remCapAh,
            cycleCapacityAh = cycleCapAh,
            uptimeSeconds = uptimeSec,
            protocolName = "AA 55"
        )
    }

    /**
     * BLE / 串口分包重组器：自动从字节流中提取完整的 7E A1 ... AA 55 帧或 140 字节 AA 55 AA FF 帧
     */
    class FrameReassembler {
        private val buffer = ByteArrayOutputStream()

        @Synchronized
        fun push(chunk: ByteArray): List<BmsData> {
            buffer.write(chunk)
            val results = mutableListOf<BmsData>()
            var bytes = buffer.toByteArray()

            while (bytes.size >= 10) {
                val newIdx = findHeader(bytes, 0x7E, 0xA1)
                val legIdx = findLegacyHeader(bytes)

                val startIdx = when {
                    newIdx >= 0 && legIdx >= 0 -> minOf(newIdx, legIdx)
                    newIdx >= 0 -> newIdx
                    legIdx >= 0 -> legIdx
                    else -> {
                        // 丢弃无效前导字节，仅保留最后3字节以防帧头被截断
                        if (bytes.size > 3) {
                            val tail = bytes.copyOfRange(bytes.size - 3, bytes.size)
                            buffer.reset()
                            buffer.write(tail)
                        }
                        return results
                    }
                }

                if (startIdx > 0) {
                    bytes = bytes.copyOfRange(startIdx, bytes.size)
                }

                if (bytes.size >= 4 && (bytes[0].toInt() and 0xFF) == 0xAA) {
                    // 老版 140 字节固定长度帧
                    if (bytes.size < 140) break
                    val frame = bytes.copyOfRange(0, 140)
                    decodeLegacyFrame(frame)?.let { results.add(it) }
                    bytes = bytes.copyOfRange(140, bytes.size)
                } else if (bytes.size >= 10 && (bytes[0].toInt() and 0xFF) == 0x7E) {
                    // 新版 7E A1 ... AA 55 帧，查找帧尾 AA 55
                    val endIdx = findTrailer(bytes, 6)
                    if (endIdx < 0) {
                        if (bytes.size > 512) {
                            // 防止异常数据无限堆积
                            bytes = bytes.copyOfRange(2, bytes.size)
                            continue
                        }
                        break
                    }
                    val frameLen = endIdx + 2
                    val frame = bytes.copyOfRange(0, frameLen)
                    decodeNewFrame(frame)?.let { results.add(it) }
                    bytes = bytes.copyOfRange(frameLen, bytes.size)
                } else {
                    break
                }
            }

            buffer.reset()
            if (bytes.isNotEmpty()) {
                buffer.write(bytes)
            }
            return results
        }

        @Synchronized
        fun clear() {
            buffer.reset()
        }

        private fun findHeader(data: ByteArray, b0: Int, b1: Int): Int {
            for (i in 0 until data.size - 1) {
                if ((data[i].toInt() and 0xFF) == b0 && (data[i + 1].toInt() and 0xFF) == b1) {
                    return i
                }
            }
            return -1
        }

        private fun findLegacyHeader(data: ByteArray): Int {
            for (i in 0 until data.size - 3) {
                if ((data[i].toInt() and 0xFF) == 0xAA &&
                    (data[i + 1].toInt() and 0xFF) == 0x55 &&
                    (data[i + 2].toInt() and 0xFF) == 0xAA &&
                    (data[i + 3].toInt() and 0xFF) == 0xFF
                ) {
                    return i
                }
            }
            return -1
        }

        private fun findTrailer(data: ByteArray, fromIndex: Int): Int {
            for (i in fromIndex until data.size - 1) {
                if ((data[i].toInt() and 0xFF) == 0xAA && (data[i + 1].toInt() and 0xFF) == 0x55) {
                    return i
                }
            }
            return -1
        }
    }

    // --- 字节序读取工具 ---
    private fun u16Le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun i16Le(b: ByteArray, off: Int): Int =
        u16Le(b, off).toShort().toInt()

    private fun u32Le(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24)

    private fun i32Le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun u16Be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun i16Be(b: ByteArray, off: Int): Int =
        u16Be(b, off).toShort().toInt()

    private fun u32Be(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFFL) shl 24) or
            ((b[off + 1].toLong() and 0xFFL) shl 16) or
            ((b[off + 2].toLong() and 0xFFL) shl 8) or
            (b[off + 3].toLong() and 0xFFL)

    private fun i32Be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)
}
