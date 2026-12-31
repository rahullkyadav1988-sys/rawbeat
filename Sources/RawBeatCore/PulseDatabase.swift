import Foundation
import SQLite3

private let SQLITE_TRANSIENT = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

final class PulseDatabase {
    let dbPath: String
    private var db: OpaquePointer?

    init(relativePath: String = "data/naivo_pulse.sqlite") {
        let cwd = FileManager.default.currentDirectoryPath
        self.dbPath = (cwd as NSString).appendingPathComponent(relativePath)
    }

    deinit {
        close()
    }

    func open() throws {
        let fm = FileManager.default
        let dir = (dbPath as NSString).deletingLastPathComponent
        try fm.createDirectory(atPath: dir, withIntermediateDirectories: true, attributes: nil)

        var handle: OpaquePointer?
        let rc = sqlite3_open_v2(
            dbPath,
            &handle,
            SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE,
            nil
        )
        guard rc == SQLITE_OK, let opened = handle else {
            let msg = handle.map { String(cString: sqlite3_errmsg($0)) } ?? "sqlite3_open_v2 failed (\(rc))"
            if let handle = handle {
                sqlite3_close(handle)
            }
            throw NSError(domain: "PulseDatabase", code: Int(rc), userInfo: [NSLocalizedDescriptionKey: msg])
        }
        db = opened

        try execute("PRAGMA journal_mode=WAL;")
        try execute("PRAGMA foreign_keys=ON;")
        try execute("PRAGMA busy_timeout=3000;")
        try createSchema()
    }

    func close() {
        if let handle = db {
            sqlite3_close(handle)
            db = nil
        }
    }

    private func execute(_ sql: String) throws {
        guard let db = db else { return }
        var errMsg: UnsafeMutablePointer<CChar>?
        let rc = sqlite3_exec(db, sql, nil, nil, &errMsg)
        if rc != SQLITE_OK {
            let message = errMsg.map { String(cString: $0) } ?? "SQLite error \(rc)"
            sqlite3_free(errMsg)
            throw NSError(domain: "PulseDatabase", code: Int(rc), userInfo: [NSLocalizedDescriptionKey: message])
        }
    }

    private func createSchema() throws {
        let schemaSQL = """
        CREATE TABLE IF NOT EXISTS sessions (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            started_at_utc TEXT NOT NULL,
            ended_at_utc TEXT,
            device_name TEXT,
            manufacturer TEXT,
            battery_start INTEGER,
            battery_end INTEGER,
            notes TEXT
        );

        CREATE TABLE IF NOT EXISTS raw_packets (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            session_id INTEGER NOT NULL,
            received_at_utc TEXT NOT NULL,
            characteristic_uuid TEXT NOT NULL,
            packet_type INTEGER,
            length INTEGER NOT NULL,
            crc_valid INTEGER NOT NULL,
            hex TEXT NOT NULL,
            FOREIGN KEY (session_id) REFERENCES sessions(id)
        );

        CREATE TABLE IF NOT EXISTS hr_samples (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            session_id INTEGER NOT NULL,
            received_at_utc TEXT NOT NULL,
            device_timestamp_utc INTEGER NOT NULL,
            sub_second_tick INTEGER NOT NULL,
            bpm INTEGER NOT NULL,
            rr_count INTEGER NOT NULL,
            status_byte_22 INTEGER NOT NULL,
            status_byte_23 INTEGER NOT NULL,
            FOREIGN KEY (session_id) REFERENCES sessions(id),
            UNIQUE(device_timestamp_utc, sub_second_tick)
        );

        CREATE TABLE IF NOT EXISTS rr_intervals (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            hr_sample_id INTEGER NOT NULL,
            device_timestamp_utc INTEGER NOT NULL,
            rr_index INTEGER NOT NULL,
            rr_ms INTEGER NOT NULL,
            is_valid_for_hrv INTEGER NOT NULL,
            FOREIGN KEY (hr_sample_id) REFERENCES hr_samples(id)
        );
        """
        try execute(schemaSQL)
    }

    private func lastErrorMessage() -> String {
        guard let db = db else { return "Database closed" }
        return String(cString: sqlite3_errmsg(db))
    }

    func createSession(
        startedAtUTC: String,
        deviceName: String?,
        manufacturer: String?,
        batteryStart: Int?,
        notes: String?
    ) -> Int64? {
        guard let db = db else { return nil }
        let sql = """
        INSERT INTO sessions (started_at_utc, device_name, manufacturer, battery_start, notes)
        VALUES (?, ?, ?, ?, ?);
        """
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
            return nil
        }
        defer { sqlite3_finalize(stmt) }

        sqlite3_bind_text(stmt, 1, startedAtUTC, -1, SQLITE_TRANSIENT)
        if let deviceName = deviceName {
            sqlite3_bind_text(stmt, 2, deviceName, -1, SQLITE_TRANSIENT)
        } else {
            sqlite3_bind_null(stmt, 2)
        }
        if let manufacturer = manufacturer {
            sqlite3_bind_text(stmt, 3, manufacturer, -1, SQLITE_TRANSIENT)
        } else {
            sqlite3_bind_null(stmt, 3)
        }
        if let batteryStart = batteryStart {
            sqlite3_bind_int(stmt, 4, Int32(batteryStart))
        } else {
            sqlite3_bind_null(stmt, 4)
        }
        if let notes = notes {
            sqlite3_bind_text(stmt, 5, notes, -1, SQLITE_TRANSIENT)
        } else {
            sqlite3_bind_null(stmt, 5)
        }

        guard sqlite3_step(stmt) == SQLITE_DONE else {
            return nil
        }
        return sqlite3_last_insert_rowid(db)
    }

    func updateSessionEnd(sessionId: Int64, endedAtUTC: String, batteryEnd: Int?, notes: String? = nil) {
        guard let db = db else { return }
        let sql: String
        if notes != nil {
            sql = "UPDATE sessions SET ended_at_utc = ?, battery_end = ?, notes = ? WHERE id = ?;"
        } else {
            sql = "UPDATE sessions SET ended_at_utc = ?, battery_end = ? WHERE id = ?;"
        }
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
            return
        }
        defer { sqlite3_finalize(stmt) }

        sqlite3_bind_text(stmt, 1, endedAtUTC, -1, SQLITE_TRANSIENT)
        if let batteryEnd = batteryEnd {
            sqlite3_bind_int(stmt, 2, Int32(batteryEnd))
        } else {
            sqlite3_bind_null(stmt, 2)
        }
        if let notes = notes {
            sqlite3_bind_text(stmt, 3, notes, -1, SQLITE_TRANSIENT)
            sqlite3_bind_int64(stmt, 4, sessionId)
        } else {
            sqlite3_bind_int64(stmt, 3, sessionId)
        }
        sqlite3_step(stmt)
    }

    @discardableResult
    func insertRawPacket(
        sessionId: Int64,
        receivedAtUTC: String,
        characteristicUUID: String,
        packetType: UInt8?,
        length: Int,
        crcValid: Bool,
        hex: String
    ) -> Bool {
        guard let db = db else { return false }
        let sql = """
        INSERT INTO raw_packets (session_id, received_at_utc, characteristic_uuid, packet_type, length, crc_valid, hex)
        VALUES (?, ?, ?, ?, ?, ?, ?);
        """
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
            return false
        }
        defer { sqlite3_finalize(stmt) }

        sqlite3_bind_int64(stmt, 1, sessionId)
        sqlite3_bind_text(stmt, 2, receivedAtUTC, -1, SQLITE_TRANSIENT)
        sqlite3_bind_text(stmt, 3, characteristicUUID, -1, SQLITE_TRANSIENT)
        if let packetType = packetType {
            sqlite3_bind_int(stmt, 4, Int32(packetType))
        } else {
            sqlite3_bind_null(stmt, 4)
        }
        sqlite3_bind_int(stmt, 5, Int32(length))
        sqlite3_bind_int(stmt, 6, crcValid ? 1 : 0)
        sqlite3_bind_text(stmt, 7, hex, -1, SQLITE_TRANSIENT)

        return sqlite3_step(stmt) == SQLITE_DONE
    }

    /// Inserts an `hr_samples` row with INSERT OR IGNORE deduplication, then inserts its
    /// child `rr_intervals` rows if the sample was newly inserted.
    /// Returns the new `hr_sample_id` if inserted, or `nil` if deduplicated or failed.
    func insertRealtimeSample(_ sample: RealtimeSample, sessionId: Int64) -> Int64? {
        guard let db = db else { return nil }
        let sampleSQL = """
        INSERT OR IGNORE INTO hr_samples (
            session_id, received_at_utc, device_timestamp_utc, sub_second_tick,
            bpm, rr_count, status_byte_22, status_byte_23
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?);
        """
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sampleSQL, -1, &stmt, nil) == SQLITE_OK else {
            return nil
        }

        sqlite3_bind_int64(stmt, 1, sessionId)
        sqlite3_bind_text(stmt, 2, sample.receivedAtUTC, -1, SQLITE_TRANSIENT)
        sqlite3_bind_int64(stmt, 3, Int64(sample.deviceTimestampUTC))
        sqlite3_bind_int(stmt, 4, Int32(sample.subSecondTick))
        sqlite3_bind_int(stmt, 5, Int32(sample.bpm))
        sqlite3_bind_int(stmt, 6, Int32(sample.rrIntervalsMs.count))
        sqlite3_bind_int(stmt, 7, Int32(sample.statusFlags.count > 0 ? sample.statusFlags[0] : 0))
        sqlite3_bind_int(stmt, 8, Int32(sample.statusFlags.count > 1 ? sample.statusFlags[1] : 0))

        let rc = sqlite3_step(stmt)
        sqlite3_finalize(stmt)

        guard rc == SQLITE_DONE else {
            return nil
        }
        guard sqlite3_changes(db) > 0 else {
            // Deduplicated by UNIQUE(device_timestamp_utc, sub_second_tick).
            return nil
        }

        let sampleId = sqlite3_last_insert_rowid(db)

        if !sample.rrIntervalsMs.isEmpty {
            let rrSQL = """
            INSERT INTO rr_intervals (hr_sample_id, device_timestamp_utc, rr_index, rr_ms, is_valid_for_hrv)
            VALUES (?, ?, ?, ?, ?);
            """
            var rrStmt: OpaquePointer?
            if sqlite3_prepare_v2(db, rrSQL, -1, &rrStmt, nil) == SQLITE_OK {
                for (index, rrMs) in sample.rrIntervalsMs.enumerated() {
                    sqlite3_reset(rrStmt)
                    sqlite3_clear_bindings(rrStmt)
                    let valid = FrameCodec.isValidRRForHRV(rrMs) ? 1 : 0
                    sqlite3_bind_int64(rrStmt, 1, sampleId)
                    sqlite3_bind_int64(rrStmt, 2, Int64(sample.deviceTimestampUTC))
                    sqlite3_bind_int(rrStmt, 3, Int32(index))
                    sqlite3_bind_int(rrStmt, 4, Int32(rrMs))
                    sqlite3_bind_int(rrStmt, 5, Int32(valid))
                    sqlite3_step(rrStmt)
                }
                sqlite3_finalize(rrStmt)
            }
        }

        return sampleId
    }
}
