package co.naivo.rawbeat.ble

import java.util.zip.CRC32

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

object FrameCodec {
    const val SOF_BYTE: Int = 0xAA
    const val TYPE_COMMAND: Int = 0x23
    const val TYPE_COMMAND_RESPONSE: Int = 0x24
    const val TYPE_REALTIME_DATA: Int = 0x28
    const val TYPE_HISTORICAL: Int = 0x2F
    const val TYPE_EVENT: Int = 0x30

    const val CMD_TOGGLE_REALTIME_HR: Int = 0x03
    const val CMD_SEND_HISTORICAL_DATA: Int = 0x16
    // Safety invariant: NEVER build or send 0x17 (buffer trim) or 0x0A (SET_CLOCK).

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

    fun decodeRealtimeData(frame: ValidatedFrame, receivedAtUtc: String): RealtimeSample? {
        if (!frame.crcValid || frame.packetType != TYPE_REALTIME_DATA || frame.payload.size < 20) {
            return null
        }
        val p = frame.payload
        val deviceTs =
            (p[2].toLong() and 0xFF) or
                ((p[3].toLong() and 0xFF) shl 8) or
                ((p[4].toLong() and 0xFF) shl 16) or
                ((p[5].toLong() and 0xFF) shl 24)
        val tick = (p[6].toInt() and 0xFF) or ((p[7].toInt() and 0xFF) shl 8)
        val bpm = p[8].toInt() and 0xFF
        val rrCountRaw = p[9].toInt() and 0xFF
        val safeRrCount = rrCountRaw.coerceAtMost(4)
        val rrList = ArrayList<Int>(safeRrCount)
        for (i in 0 until safeRrCount) {
            val offset = 10 + i * 2
            val rrMs = (p[offset].toInt() and 0xFF) or ((p[offset + 1].toInt() and 0xFF) shl 8)
            rrList.add(rrMs)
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

    fun isValidRrForHrv(rrMs: Int): Boolean = rrMs in 300..2000
}
