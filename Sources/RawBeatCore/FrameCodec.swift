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

enum FrameCodec {
    static let sofByte: UInt8 = 0xAA
    static let commandPacketType: UInt8 = 0x23
    static let commandResponsePacketType: UInt8 = 0x24
    static let realtimeDataPacketType: UInt8 = 0x28
    static let eventPacketType: UInt8 = 0x30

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
}
