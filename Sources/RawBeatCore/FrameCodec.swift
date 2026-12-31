import Foundation

struct ValidatedFrame {
    let sofValid: Bool
    let lengthValid: Bool
    let crc8Valid: Bool
    let crc32Valid: Bool
    let crcValid: Bool
    let declaredLength: UInt16?
    let packetType: UInt8?
    let payload: [UInt8]
    let rawHex: String
}

struct RealtimeSample {
    let receivedAtUTC: String
    let deviceTimestampUTC: UInt32
    let subSecondTick: UInt16
    let bpm: UInt8
    let rrCountRaw: UInt8
    let rrIntervalsMs: [UInt16]
    let statusFlags: [UInt8]
    let crcValid: Bool
    let rawHex: String
}

struct HistoricalSample {
    let timestampMs: Int64
    let deviceTimestampUTC: UInt32
    let seq: UInt16
    let hrBpm: UInt8
    let rrIntervalsMs: [UInt16]
    let skinTempRaw: UInt16
    let skinTempDeltaC: Double
    let accelX: Float
    let accelY: Float
    let accelZ: Float
    let gravityMag: Float
    let syncedAtUTC: String
}

struct MetadataFrame {
    let subtype: UInt8
    let deviceTimestampUTC: UInt32
    let trimPointer: UInt32
    let recordCount: UInt32
    let isHistoryEnd: Bool
    let isHistoryComplete: Bool
}

enum FrameCodec {
    static let sofByte: UInt8 = 0xAA
    static let commandPacketType: UInt8 = 0x23
    static let commandResponsePacketType: UInt8 = 0x24
    static let realtimeDataPacketType: UInt8 = 0x28
    static let historicalDataPacketType: UInt8 = 0x2F
    static let eventPacketType: UInt8 = 0x30
    static let metadataPacketType: UInt8 = 0x31

    static let cmdToggleRealtimeHR: UInt8 = 0x03
    static let cmdSetClock: UInt8 = 0x0A
    static let cmdSendHistoricalData: UInt8 = 0x16
    static let cmdHistoricalDataResult: UInt8 = 0x17
    static let minValidRtcEpoch: UInt32 = 1_577_836_800 // 2020-01-01T00:00:00Z

    static func formatHex(_ data: Data) -> String {
        data.map { String(format: "%02X", $0) }.joined(separator: " ")
    }

    static func formatHex(_ bytes: [UInt8]) -> String {
        bytes.map { String(format: "%02X", $0) }.joined(separator: " ")
    }

    static func crc8(data: [UInt8]) -> UInt8 {
        var crc: UInt8 = 0x00
        for byte in data {
            crc ^= byte
            for _ in 0..<8 {
                if (crc & 0x80) != 0 {
                    crc = (crc << 1) ^ 0x07
                } else {
                    crc <<= 1
                }
            }
        }
        return crc
    }

    static func crc32IEEE(data: [UInt8]) -> UInt32 {
        var crc: UInt32 = 0xFFFF_FFFF
        for byte in data {
            crc ^= UInt32(byte)
            for _ in 0..<8 {
                if (crc & 1) != 0 {
                    crc = (crc >> 1) ^ 0xEDB8_8320
                } else {
                    crc >>= 1
                }
            }
        }
        return crc ^ 0xFFFF_FFFF
    }

    static func buildCommandFrame(payload: [UInt8]) -> (data: Data, length: UInt16, crc8: UInt8, crc32: UInt32) {
        let length = UInt16(payload.count + 4)
        let lengthBytes: [UInt8] = [
            UInt8(length & 0xFF),
            UInt8((length >> 8) & 0xFF)
        ]
        let headerCRC8 = crc8(data: lengthBytes)
        let payloadCRC32 = crc32IEEE(data: payload)
        let crcBytes: [UInt8] = [
            UInt8(payloadCRC32 & 0xFF),
            UInt8((payloadCRC32 >> 8) & 0xFF),
            UInt8((payloadCRC32 >> 16) & 0xFF),
            UInt8((payloadCRC32 >> 24) & 0xFF)
        ]
        let frame = [sofByte] + lengthBytes + [headerCRC8] + payload + crcBytes
        return (Data(frame), length, headerCRC8, payloadCRC32)
    }

    static func validateFrame(data: Data) -> ValidatedFrame {
        let bytes = [UInt8](data)
        let rawHex = formatHex(bytes)

        guard bytes.count >= 8 else {
            return ValidatedFrame(
                sofValid: bytes.first == sofByte,
                lengthValid: false,
                crc8Valid: false,
                crc32Valid: false,
                crcValid: false,
                declaredLength: nil,
                packetType: bytes.count >= 5 ? bytes[4] : nil,
                payload: [],
                rawHex: rawHex
            )
        }

        let sofValid = (bytes[0] == sofByte)
        let declaredLength = UInt16(bytes[1]) | (UInt16(bytes[2]) << 8)
        let expectedTotal = 4 + Int(declaredLength)
        let lengthValid = (declaredLength >= 4) && (bytes.count == expectedTotal)

        let expectedCRC8 = crc8(data: [bytes[1], bytes[2]])
        let crc8Valid = (bytes[3] == expectedCRC8)

        let payload: [UInt8]
        let crc32Valid: Bool
        if lengthValid {
            let payloadEnd = bytes.count - 4
            payload = Array(bytes[4..<payloadEnd])
            let expectedCRC32 = crc32IEEE(data: payload)
            let actualCRC32 =
                UInt32(bytes[payloadEnd]) |
                (UInt32(bytes[payloadEnd + 1]) << 8) |
                (UInt32(bytes[payloadEnd + 2]) << 16) |
                (UInt32(bytes[payloadEnd + 3]) << 24)
            crc32Valid = (actualCRC32 == expectedCRC32)
        } else {
            payload = []
            crc32Valid = false
        }

        let packetType = payload.first ?? (bytes.count >= 5 ? bytes[4] : nil)
        let crcValid = sofValid && lengthValid && crc8Valid && crc32Valid

        return ValidatedFrame(
            sofValid: sofValid,
            lengthValid: lengthValid,
            crc8Valid: crc8Valid,
            crc32Valid: crc32Valid,
            crcValid: crcValid,
            declaredLength: declaredLength,
            packetType: packetType,
            payload: payload,
            rawHex: rawHex
        )
    }

    static func decodeRealtimeData(frame: ValidatedFrame, receivedAtUTC: String) -> RealtimeSample? {
        guard frame.crcValid,
              frame.packetType == realtimeDataPacketType,
              frame.payload.count >= 20 else {
            return nil
        }

        // Payload layout (frame bytes 4..23 -> payload indices 0..19):
        //  0: 0x28 packet type
        //  1: sub-type (0x02)
        //  2..5: Unix UTC timestamp (UInt32 LE)
        //  6..7: sub-second tick counter (UInt16 LE)
        //  8: heart rate in BPM (UInt8)
        //  9: RR-interval count (0..4, UInt8)
        // 10..17: up to 4 RR intervals (UInt16 LE, ms)
        // 18..19: status / sensor-contact flags
        let p = frame.payload
        let deviceTimestamp =
            UInt32(p[2]) |
            (UInt32(p[3]) << 8) |
            (UInt32(p[4]) << 16) |
            (UInt32(p[5]) << 24)
        let subSecondTick = UInt16(p[6]) | (UInt16(p[7]) << 8)
        let bpm = p[8]
        let rrCountRaw = p[9]
        let safeRRCount = min(Int(rrCountRaw), 4)

        var rrIntervals: [UInt16] = []
        rrIntervals.reserveCapacity(safeRRCount)
        for i in 0..<safeRRCount {
            let offset = 10 + (i * 2)
            let rrMs = UInt16(p[offset]) | (UInt16(p[offset + 1]) << 8)
            rrIntervals.append(rrMs)
        }

        let statusFlags: [UInt8] = [p[18], p[19]]

        return RealtimeSample(
            receivedAtUTC: receivedAtUTC,
            deviceTimestampUTC: deviceTimestamp,
            subSecondTick: subSecondTick,
            bpm: bpm,
            rrCountRaw: rrCountRaw,
            rrIntervalsMs: rrIntervals,
            statusFlags: statusFlags,
            crcValid: frame.crcValid,
            rawHex: frame.rawHex
        )
    }

    static func isValidRRForHRV(_ rrMs: UInt16) -> Bool {
        return rrMs >= 300 && rrMs <= 2000
    }

    private static func readU16LE(_ p: [UInt8], _ offset: Int) -> UInt16 {
        return UInt16(p[offset]) | (UInt16(p[offset + 1]) << 8)
    }

    private static func readU32LE(_ p: [UInt8], _ offset: Int) -> UInt32 {
        return UInt32(p[offset]) |
            (UInt32(p[offset + 1]) << 8) |
            (UInt32(p[offset + 2]) << 16) |
            (UInt32(p[offset + 3]) << 24)
    }

    private static func readF32LE(_ p: [UInt8], _ offset: Int) -> Float {
        let bits = readU32LE(p, offset)
        return Float(bitPattern: bits)
    }

    /// Builds SET_CLOCK (0x0A) command frame to synchronize the strap RTC.
    static func buildSetClockCommand(unixEpochSeconds: UInt32) -> (data: Data, length: UInt16, crc8: UInt8, crc32: UInt32) {
        let payload: [UInt8] = [
            commandPacketType,
            0x01,
            cmdSetClock,
            0x00,
            UInt8(unixEpochSeconds & 0xFF),
            UInt8((unixEpochSeconds >> 8) & 0xFF),
            UInt8((unixEpochSeconds >> 16) & 0xFF),
            UInt8((unixEpochSeconds >> 24) & 0xFF),
        ]
        return buildCommandFrame(payload: payload)
    }

    /// Builds SEND_HISTORICAL_DATA (0x16) command frame.
    static func buildSendHistoricalDataCommand() -> (data: Data, length: UInt16, crc8: UInt8, crc32: UInt32) {
        let payload: [UInt8] = [commandPacketType, 0x01, cmdSendHistoricalData, 0x00]
        return buildCommandFrame(payload: payload)
    }

    /// Builds HISTORICAL_DATA_RESULT (0x17) trim ACK frame.
    /// IMPORTANT: Only send after the preceding 0x2F batch has committed to SQLite!
    static func buildHistoricalDataResultCommand(trimPointer: UInt32) -> (data: Data, length: UInt16, crc8: UInt8, crc32: UInt32) {
        let payload: [UInt8] = [
            commandPacketType,
            0x01,
            cmdHistoricalDataResult,
            0x01, // success ACK
            UInt8(trimPointer & 0xFF),
            UInt8((trimPointer >> 8) & 0xFF),
            UInt8((trimPointer >> 16) & 0xFF),
            UInt8((trimPointer >> 24) & 0xFF),
        ]
        return buildCommandFrame(payload: payload)
    }

    /// Decodes WHOOP 4.0 0x2F historical data payload using verified offsets:
    ///   payload[0]     = 0x2F
    ///   payload[2..3]  = seq (u16 LE)
    ///   payload[7..10] = Unix UTC epoch seconds (u32 LE)
    ///   payload[17]    = HR BPM (u8)
    ///   payload[18..25]= up to 4 RR intervals (u16 LE, 300..2000ms)
    ///   payload[36..47]= accel/gravity vector 3x float32 LE (~1g magnitude)
    ///   payload[64..65]= skin temp raw (u16 LE)
    static func decodeHistoricalData(frame: ValidatedFrame, receivedAtUTC: String) -> HistoricalSample? {
        guard frame.crcValid,
              frame.packetType == historicalDataPacketType,
              frame.payload.count >= 48 else {
            return nil
        }

        let p = frame.payload
        let seq = readU16LE(p, 2)
        let deviceTs = readU32LE(p, 7)
        let hrBpm = p[17]

        var rrIntervals: [UInt16] = []
        rrIntervals.reserveCapacity(4)
        for i in 0..<4 {
            let off = 18 + (i * 2)
            if off + 1 < p.count {
                let rr = readU16LE(p, off)
                if isValidRRForHRV(rr) {
                    rrIntervals.append(rr)
                }
            }
        }

        let ax = readF32LE(p, 36)
        let ay = readF32LE(p, 40)
        let az = readF32LE(p, 44)
        let mag = (ax.isFinite && ay.isFinite && az.isFinite) ? sqrt(ax * ax + ay * ay + az * az) : 0.0

        let skinRaw: UInt16 = p.count >= 66 ? readU16LE(p, 64) : 0
        // Relative skin temperature delta estimate centered near 33.5C nominal raw midpoint
        let skinDeltaC: Double = skinRaw > 0 ? ((Double(skinRaw) / 100.0) - 33.5) : 0.0

        let tsMs: Int64 = Int64(deviceTs) * 1000 + Int64(seq % 1000)

        return HistoricalSample(
            timestampMs: tsMs,
            deviceTimestampUTC: deviceTs,
            seq: seq,
            hrBpm: hrBpm,
            rrIntervalsMs: rrIntervals,
            skinTempRaw: skinRaw,
            skinTempDeltaC: skinDeltaC.isFinite ? skinDeltaC : 0.0,
            accelX: ax.isFinite ? ax : 0.0,
            accelY: ay.isFinite ? ay : 0.0,
            accelZ: az.isFinite ? az : 0.0,
            gravityMag: mag.isFinite ? mag : 0.0,
            syncedAtUTC: receivedAtUTC
        )
    }

    /// Decodes WHOOP 4.0 0x31 metadata frame:
    ///   payload[0]     = 0x31
    ///   payload[1]     = subtype (0xD5, 0xD4, 0xD1, 0x02=HISTORY_END, 0x03=HISTORY_COMPLETE)
    ///   payload[3..6]  = device Unix UTC (u32 LE)
    ///   payload[7..10] = trim pointer (u32 LE)
    ///   payload[11..14]= record count (u32 LE)
    static func decodeMetadata(frame: ValidatedFrame) -> MetadataFrame? {
        guard frame.crcValid,
              frame.packetType == metadataPacketType,
              frame.payload.count >= 7 else {
            return nil
        }
        let p = frame.payload
        let subtype = p[1]
        let deviceTs = readU32LE(p, 3)
        let trimPtr = p.count >= 11 ? readU32LE(p, 7) : 0
        let recCount = p.count >= 15 ? readU32LE(p, 11) : 0
        let isEnd = (subtype == 0x02 || subtype == 0xD1 || subtype == 0xD4 || subtype == 0xD5) && trimPtr > 0
        let isComplete = (subtype == 0x03) || ((subtype == 0x02 || subtype == 0xD1) && recCount == 0 && trimPtr == 0)

        return MetadataFrame(
            subtype: subtype,
            deviceTimestampUTC: deviceTs,
            trimPointer: trimPtr,
            recordCount: recCount,
            isHistoryEnd: isEnd,
            isHistoryComplete: isComplete
        )
    }
}
