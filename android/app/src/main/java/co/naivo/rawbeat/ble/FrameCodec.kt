package co.naivo.rawbeat.ble

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.sqrt

data class ValidatedFrame(
    val sofValid: Boolean,
    val lengthValid: Boolean,
    val crc8Valid: Boolean,
    val crc32Valid: Boolean,
    val crcValid: Boolean,
    val declaredLength: Int?,
    val packetType: Int?,
    val payload: ByteArray,
    val rawHex: String,
)

data class RealtimeSample(
    val receivedAtUtc: String,
    val deviceTimestampUtc: Long,
    val subSecondTick: Int,
    val bpm: Int,
    val rrCountRaw: Int,
    val rrIntervalsMs: List<Int>,
    val statusByte22: Int,
    val statusByte23: Int,
    val crcValid: Boolean,
    val rawHex: String,
)

data class HistoricalSample(
    val timestampMs: Long,
    val deviceTimestampUtc: Long,
    val seq: Int,
    val hrBpm: Int,
    val rrIntervalsMs: List<Int>,
    val skinTempRaw: Int,
    val skinTempDeltaC: Double,
    val accelX: Float,
    val accelY: Float,
    val accelZ: Float,
    val gravityMag: Float,
    val syncedAtUtc: String,
)

enum class MetadataKind {
    HISTORY_END,
    HISTORY_COMPLETE,
    CLOCK_INFO,
    OTHER,
}

data class MetadataFrame(
    val subtype: Int,
    val kind: MetadataKind,
    val deviceTimestampUtc: Long?,
    val trimPointer: Long?,
    val recordCount: Long?,
)

object FrameCodec {
    const val SOF_BYTE: Int = 0xAA
    const val TYPE_COMMAND: Int = 0x23
    const val TYPE_COMMAND_RESPONSE: Int = 0x24
    const val TYPE_REALTIME_DATA: Int = 0x28
    const val TYPE_HISTORICAL: Int = 0x2F
    const val TYPE_EVENT: Int = 0x30
    const val TYPE_METADATA: Int = 0x31

    const val CMD_TOGGLE_REALTIME_HR: Int = 0x03
    const val CMD_SET_CLOCK: Int = 0x0A
    const val CMD_SEND_HISTORICAL_DATA: Int = 0x16
    const val CMD_HISTORICAL_DATA_RESULT: Int = 0x17
    const val CMD_EXPERIMENTAL_BUZZ: Int = 0x4F

    // RTC sanity threshold: 2020-01-01T00:00:00Z
    const val MIN_VALID_RTC_EPOCH: Long = 1577836800L

    // Metadata subtypes observed on WHOOP 4.0 0x31 frames
    const val META_HISTORY_START_OR_END: Int = 0xD5
    const val META_HISTORY_COMPLETE_ALT: Int = 0xD4
    const val META_TRIM_EVENT: Int = 0xD1
    const val META_HISTORY_END_EXPLICIT: Int = 0x02
    const val META_HISTORY_COMPLETE_EXPLICIT: Int = 0x03

    fun formatHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    fun parseHex(hex: String): ByteArray {
        val clean = hex.replace(" ", "").replace("\n", "").trim()
        require(clean.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun crc8(data: ByteArray): Int {
        var crc = 0x00
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 0x80) != 0) {
                    ((crc shl 1) xor 0x07) and 0xFF
                } else {
                    (crc shl 1) and 0xFF
                }
            }
        }
        return crc
    }

    fun crc32Ieee(data: ByteArray): Long {
        val crc = CRC32()
        crc.update(data)
        return crc.value
    }

    fun buildCommandFrame(payload: ByteArray): ByteArray {
        val length = payload.size + 4
        val lenBytes = byteArrayOf((length and 0xFF).toByte(), ((length shr 8) and 0xFF).toByte())
        val headerCrc8 = crc8(lenBytes).toByte()
        val payloadCrc32 = crc32Ieee(payload)
        val crcBytes = byteArrayOf(
            (payloadCrc32 and 0xFF).toByte(),
            ((payloadCrc32 shr 8) and 0xFF).toByte(),
            ((payloadCrc32 shr 16) and 0xFF).toByte(),
            ((payloadCrc32 shr 24) and 0xFF).toByte(),
        )
        return byteArrayOf(SOF_BYTE.toByte()) + lenBytes + byteArrayOf(headerCrc8) + payload + crcBytes
    }

    fun buildToggleRealtimeHrCommand(seq: Int, enabled: Boolean): ByteArray =
        buildCommandFrame(
            byteArrayOf(
                TYPE_COMMAND.toByte(),
                (seq and 0xFF).toByte(),
                CMD_TOGGLE_REALTIME_HR.toByte(),
                (if (enabled) 0x01 else 0x00).toByte(),
            )
        )

    fun buildSendHistoricalDataZeroTrim(seq: Int = 1): ByteArray =
        buildCommandFrame(
            byteArrayOf(
                TYPE_COMMAND.toByte(),
                (seq and 0xFF).toByte(),
                CMD_SEND_HISTORICAL_DATA.toByte(),
                0x00.toByte(),
            )
        )

    /**
     * Builds SET_CLOCK (0x0A) with little-endian Unix epoch seconds so the strap
     * timestamps and retains overnight sleep data in flash.
     */
    fun buildSetClockCommand(seq: Int, epochSeconds: Long): ByteArray {
        val payload = ByteArray(7)
        payload[0] = TYPE_COMMAND.toByte()
        payload[1] = (seq and 0xFF).toByte()
        payload[2] = CMD_SET_CLOCK.toByte()
        payload[3] = (epochSeconds and 0xFF).toByte()
        payload[4] = ((epochSeconds shr 8) and 0xFF).toByte()
        payload[5] = ((epochSeconds shr 16) and 0xFF).toByte()
        payload[6] = ((epochSeconds shr 24) and 0xFF).toByte()
        return buildCommandFrame(payload)
    }

    /**
     * Builds HISTORICAL_DATA_RESULT (0x17) ACK with the strap's trim pointer.
     * ONLY call after the SQLite transaction for the preceding 0x2F batch commits safely.
     */
    fun buildHistoricalDataResultCommand(seq: Int, trimPointer: Long): ByteArray {
        val payload = ByteArray(7)
        payload[0] = TYPE_COMMAND.toByte()
        payload[1] = (seq and 0xFF).toByte()
        payload[2] = CMD_HISTORICAL_DATA_RESULT.toByte()
        payload[3] = (trimPointer and 0xFF).toByte()
        payload[4] = ((trimPointer shr 8) and 0xFF).toByte()
        payload[5] = ((trimPointer shr 16) and 0xFF).toByte()
        payload[6] = ((trimPointer shr 24) and 0xFF).toByte()
        return buildCommandFrame(payload)
    }

    /** Experimental disabled-by-default haptic pulse frame for Diagnostics testing only. */
    fun buildExperimentalBuzzCommand(seq: Int): ByteArray =
        buildCommandFrame(
            byteArrayOf(
                TYPE_COMMAND.toByte(),
                (seq and 0xFF).toByte(),
                CMD_EXPERIMENTAL_BUZZ.toByte(),
                0x01.toByte(),
            )
        )

    fun validateFrame(bytes: ByteArray): ValidatedFrame {
        val rawHex = formatHex(bytes)
        if (bytes.size < 8) {
            return ValidatedFrame(
                sofValid = bytes.isNotEmpty() && (bytes[0].toInt() and 0xFF) == SOF_BYTE,
                lengthValid = false,
                crc8Valid = false,
                crc32Valid = false,
                crcValid = false,
                declaredLength = null,
                packetType = if (bytes.size >= 5) bytes[4].toInt() and 0xFF else null,
                payload = ByteArray(0),
                rawHex = rawHex,
            )
        }

        val sofValid = (bytes[0].toInt() and 0xFF) == SOF_BYTE
        val declaredLen = (bytes[1].toInt() and 0xFF) or ((bytes[2].toInt() and 0xFF) shl 8)
        val lengthValid = declaredLen >= 4 && bytes.size == 4 + declaredLen
        val expectedCrc8 = crc8(byteArrayOf(bytes[1], bytes[2]))
        val crc8Valid = (bytes[3].toInt() and 0xFF) == expectedCrc8

        val payload: ByteArray
        val crc32Valid: Boolean
        if (lengthValid) {
            val payloadEnd = bytes.size - 4
            payload = bytes.copyOfRange(4, payloadEnd)
            val expectedCrc32 = crc32Ieee(payload)
            val actualCrc32 =
                (bytes[payloadEnd].toLong() and 0xFF) or
                    ((bytes[payloadEnd + 1].toLong() and 0xFF) shl 8) or
                    ((bytes[payloadEnd + 2].toLong() and 0xFF) shl 16) or
                    ((bytes[payloadEnd + 3].toLong() and 0xFF) shl 24)
            crc32Valid = actualCrc32 == expectedCrc32
        } else {
            payload = ByteArray(0)
            crc32Valid = false
        }

        val packetType = if (payload.isNotEmpty()) payload[0].toInt() and 0xFF else (if (bytes.size >= 5) bytes[4].toInt() and 0xFF else null)
        return ValidatedFrame(
            sofValid = sofValid,
            lengthValid = lengthValid,
            crc8Valid = crc8Valid,
            crc32Valid = crc32Valid,
            crcValid = sofValid && lengthValid && crc8Valid && crc32Valid,
            declaredLength = declaredLen,
            packetType = packetType,
            payload = payload,
            rawHex = rawHex,
        )
    }

    private fun readU16Le(p: ByteArray, offset: Int): Int {
        if (offset + 1 >= p.size) return 0
        return (p[offset].toInt() and 0xFF) or ((p[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readU32Le(p: ByteArray, offset: Int): Long {
        if (offset + 3 >= p.size) return 0L
        return (p[offset].toLong() and 0xFF) or
            ((p[offset + 1].toLong() and 0xFF) shl 8) or
            ((p[offset + 2].toLong() and 0xFF) shl 16) or
            ((p[offset + 3].toLong() and 0xFF) shl 24)
    }

    private fun readF32Le(p: ByteArray, offset: Int): Float {
        if (offset + 3 >= p.size) return 0f
        val v = ByteBuffer.wrap(p, offset, 4).order(ByteOrder.LITTLE_ENDIAN).float
        return if (v.isFinite()) v else 0f
    }

    fun decodeRealtimeData(frame: ValidatedFrame, receivedAtUtc: String): RealtimeSample? {
        if (!frame.crcValid || frame.packetType != TYPE_REALTIME_DATA || frame.payload.size < 20) {
            return null
        }
        val p = frame.payload
        val deviceTs = readU32Le(p, 2)
        val tick = readU16Le(p, 6)
        val bpm = p[8].toInt() and 0xFF
        val rrCountRaw = p[9].toInt() and 0xFF
        val safeRrCount = rrCountRaw.coerceAtMost(4)
        val rrList = ArrayList<Int>(safeRrCount)
        for (i in 0 until safeRrCount) {
            rrList.add(readU16Le(p, 10 + i * 2))
        }
        return RealtimeSample(
            receivedAtUtc = receivedAtUtc,
            deviceTimestampUtc = deviceTs,
            subSecondTick = tick,
            bpm = bpm,
            rrCountRaw = rrCountRaw,
            rrIntervalsMs = rrList,
            statusByte22 = p[18].toInt() and 0xFF,
            statusByte23 = p[19].toInt() and 0xFF,
            crcValid = frame.crcValid,
            rawHex = frame.rawHex,
        )
    }

    /**
     * Decodes captured 0x2F historical telemetry frames on 61080005.
     * Verified against real hardware capture docs/history_packet_analysis.md:
     *   payload[2..3]  = sequence u16 LE
     *   payload[7..10] = Unix timestamp UTC u32 LE
     *   payload[17]    = HR BPM u8
     *   payload[18..25]= RR intervals u16 LE (filtered 300..2000 ms)
     *   payload[36..47]= Gravity / accel vector (3x float32 LE, ~1g magnitude)
     *   payload[64..65]= Skin temperature raw u16 LE (mapped to safe delta °C)
     */
    fun decodeHistoricalData(frame: ValidatedFrame, syncedAtUtc: String): HistoricalSample? {
        if (!frame.crcValid || frame.packetType != TYPE_HISTORICAL || frame.payload.size < 20) {
            return null
        }
        val p = frame.payload
        val seq = readU16Le(p, 2)
        val deviceTs = readU32Le(p, 7)
        val fallbackTs = System.currentTimeMillis() / 1000L
        val validTs = if (deviceTs in MIN_VALID_RTC_EPOCH..2_200_000_000L) deviceTs else fallbackTs

        val hrRaw = p[17].toInt() and 0xFF
        val hrBpm = if (hrRaw in 30..230) hrRaw else 0

        val rrList = ArrayList<Int>(4)
        for (i in 0 until 4) {
            val offset = 18 + i * 2
            if (offset + 1 < p.size) {
                val rr = readU16Le(p, offset)
                if (isValidRrForHrv(rr)) rrList.add(rr)
            }
        }

        val ax = if (p.size >= 48) readF32Le(p, 36).coerceIn(-8f, 8f) else 0f
        val ay = if (p.size >= 48) readF32Le(p, 40).coerceIn(-8f, 8f) else 0f
        val az = if (p.size >= 48) readF32Le(p, 44).coerceIn(-8f, 8f) else 1f
        val mag = sqrt((ax * ax + ay * ay + az * az).toDouble()).toFloat()

        val skinRaw = if (p.size >= 66) readU16Le(p, 64) else 0
        val skinDeltaC = if (skinRaw in 100..2000) ((skinRaw - 500) / 100.0).coerceIn(-4.0, 4.0) else 0.0

        val timestampMs = validTs * 1000L + (seq % 1000)
        return HistoricalSample(
            timestampMs = timestampMs,
            deviceTimestampUtc = deviceTs,
            seq = seq,
            hrBpm = hrBpm,
            rrIntervalsMs = rrList,
            skinTempRaw = skinRaw,
            skinTempDeltaC = skinDeltaC,
            accelX = ax,
            accelY = ay,
            accelZ = az,
            gravityMag = mag,
            syncedAtUtc = syncedAtUtc,
        )
    }

    /**
     * Decodes 0x31 metadata frames for RTC sanity check, HISTORY_END trim pointer,
     * and HISTORY_COMPLETE completion signal.
     */
    fun decodeMetadata(frame: ValidatedFrame): MetadataFrame? {
        if (!frame.crcValid || frame.packetType != TYPE_METADATA || frame.payload.size < 4) {
            return null
        }
        val p = frame.payload
        val subtype = p[1].toInt() and 0xFF
        val deviceTs = if (p.size >= 7) {
            val cand = readU32Le(p, 3)
            if (cand > 0L) cand else null
        } else null
        val trimPtr = if (p.size >= 11) {
            val cand = readU32Le(p, 7)
            if (cand > 0L) cand else null
        } else null
        val recCount = if (p.size >= 15) {
            val cand = readU32Le(p, 11)
            if (cand >= 0L) cand else null
        } else null

        val kind = when {
            subtype == META_HISTORY_COMPLETE_EXPLICIT || subtype == META_HISTORY_COMPLETE_ALT -> MetadataKind.HISTORY_COMPLETE
            subtype == META_HISTORY_END_EXPLICIT || (subtype == META_HISTORY_START_OR_END && trimPtr != null && trimPtr > 0L) -> {
                if (recCount == 0L) MetadataKind.HISTORY_COMPLETE else MetadataKind.HISTORY_END
            }
            subtype == META_TRIM_EVENT -> MetadataKind.HISTORY_END
            deviceTs != null -> MetadataKind.CLOCK_INFO
            else -> MetadataKind.OTHER
        }

        return MetadataFrame(
            subtype = subtype,
            kind = kind,
            deviceTimestampUtc = deviceTs,
            trimPointer = trimPtr,
            recordCount = recCount,
        )
    }

    fun isValidRrForHrv(rrMs: Int): Boolean = rrMs in 300..2000
}
