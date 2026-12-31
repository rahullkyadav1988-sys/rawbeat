import Foundation
import SQLite3

private let SQLITE_TRANSIENT = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

final class PulseDatabase {
    let dbPath: String
    private var db: OpaquePointer?

    init(relativePath: String = "data/naivo_pulse.sqlite") {
        // Prefer explicit --db <path> CLI arg or RAWBEAT_DB_PATH env var when launched from RawBeat.app
        var explicitPath: String? = ProcessInfo.processInfo.environment["RAWBEAT_DB_PATH"]
        let args = CommandLine.arguments
        if let idx = args.firstIndex(of: "--db"), idx + 1 < args.count {
            explicitPath = args[idx + 1]
        }
        if let explicit = explicitPath, !explicit.isEmpty {
            self.dbPath = (explicit as NSString).expandingTildeInPath
        } else if relativePath.hasPrefix("/") {
            self.dbPath = relativePath
        } else {
            let cwd = FileManager.default.currentDirectoryPath
            self.dbPath = (cwd as NSString).appendingPathComponent(relativePath)
        }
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

        -- RawBeat v1.2 mirrored schema tables
        CREATE TABLE IF NOT EXISTS historical_samples (
            timestamp_ms INTEGER PRIMARY KEY,
            device_timestamp_utc INTEGER NOT NULL,
            seq INTEGER NOT NULL,
            hr_bpm INTEGER NOT NULL,
            rr_json TEXT NOT NULL,
            skin_temp_raw INTEGER NOT NULL,
            skin_temp_delta_c REAL NOT NULL,
            accel_x REAL NOT NULL,
            accel_y REAL NOT NULL,
            accel_z REAL NOT NULL,
            gravity_mag REAL NOT NULL,
            synced_at_utc TEXT NOT NULL
        );

        CREATE TABLE IF NOT EXISTS sleep_sessions (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            start_ms INTEGER UNIQUE NOT NULL,
            end_ms INTEGER NOT NULL,
            time_in_bed_min INTEGER NOT NULL,
            total_sleep_min INTEGER NOT NULL,
            efficiency_pct REAL NOT NULL,
            restorative_pct REAL NOT NULL,
            latency_min INTEGER NOT NULL,
            wake_events INTEGER NOT NULL,
            performance_pct REAL NOT NULL,
            debt_min INTEGER NOT NULL,
            consistency_pct REAL NOT NULL,
            awake_min INTEGER NOT NULL,
            light_min INTEGER NOT NULL,
            deep_min INTEGER NOT NULL,
            rem_min INTEGER NOT NULL,
            overnight_rhr INTEGER NOT NULL,
            lowest_hr INTEGER NOT NULL,
            avg_hrv_ms REAL NOT NULL,
            resp_rate_brpm REAL NOT NULL,
            skin_temp_delta_c REAL NOT NULL,
            is_nap INTEGER NOT NULL DEFAULT 0
        );

        CREATE TABLE IF NOT EXISTS sleep_epochs (
            session_id INTEGER NOT NULL,
            epoch_ts_ms INTEGER NOT NULL,
            stage TEXT NOT NULL,
            hr_bpm INTEGER NOT NULL,
            hrv_ms REAL NOT NULL,
            motion_score REAL NOT NULL,
            PRIMARY KEY (session_id, epoch_ts_ms),
            FOREIGN KEY (session_id) REFERENCES sleep_sessions(id) ON DELETE CASCADE
        );

        CREATE TABLE IF NOT EXISTS daily_metrics (
            date_iso TEXT PRIMARY KEY,
            recovery_pct INTEGER NOT NULL,
            strain_score REAL NOT NULL,
            est_kcal INTEGER NOT NULL,
            avg_hrv_ms REAL NOT NULL,
            rhr_bpm INTEGER NOT NULL,
            resp_rate_brpm REAL NOT NULL,
            skin_temp_delta_c REAL NOT NULL,
            stress_avg REAL NOT NULL
        );

        CREATE TABLE IF NOT EXISTS smart_alarms (
            id INTEGER PRIMARY KEY,
            mode TEXT NOT NULL,
            hour INTEGER NOT NULL,
            minute INTEGER NOT NULL,
            goal_pct INTEGER NOT NULL,
            wake_window_min INTEGER NOT NULL,
            bypass_silent INTEGER NOT NULL,
            enabled INTEGER NOT NULL,
            updated_at_utc TEXT NOT NULL
        );

        CREATE TABLE IF NOT EXISTS user_profile (
            id INTEGER PRIMARY KEY CHECK (id = 1),
            age INTEGER NOT NULL,
            weight_kg REAL NOT NULL,
            sex TEXT NOT NULL,
            resting_hr INTEGER NOT NULL,
            max_hr INTEGER NOT NULL,
            sleep_need_min INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS journal_entries (
            entry_date TEXT PRIMARY KEY,
            habits_json TEXT NOT NULL DEFAULT '[]',
            notes TEXT NOT NULL DEFAULT '',
            updated_at_utc TEXT NOT NULL
        );

        CREATE TABLE IF NOT EXISTS sync_status (
            id INTEGER PRIMARY KEY CHECK (id = 1),
            is_syncing INTEGER NOT NULL DEFAULT 0,
            synced_count INTEGER NOT NULL DEFAULT 0,
            last_sync_epoch INTEGER NOT NULL DEFAULT 0,
            rtc_status TEXT NOT NULL DEFAULT 'UNKNOWN',
            last_log TEXT NOT NULL DEFAULT '',
            updated_at_utc TEXT NOT NULL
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

    /// Atomically commits a batch of decoded `0x2F` historical samples into SQLite.
    /// Returns the number of newly inserted (non-duplicate) rows.
    /// Throws if the transaction fails so the caller MUST NOT send `0x17` trim ACK on failure.
    func insertHistoricalBatch(_ samples: [HistoricalSample]) throws -> Int {
        guard let db = db, !samples.isEmpty else { return 0 }
        try execute("BEGIN IMMEDIATE TRANSACTION;")
        var inserted = 0
        do {
            let sql = """
            INSERT OR IGNORE INTO historical_samples (
                timestamp_ms, device_timestamp_utc, seq, hr_bpm, rr_json,
                skin_temp_raw, skin_temp_delta_c, accel_x, accel_y, accel_z,
                gravity_mag, synced_at_utc
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
            """
            var stmt: OpaquePointer?
            guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
                throw NSError(domain: "PulseDatabase", code: 1001, userInfo: [NSLocalizedDescriptionKey: lastErrorMessage()])
            }
            defer { sqlite3_finalize(stmt) }

            for s in samples {
                sqlite3_reset(stmt)
                sqlite3_clear_bindings(stmt)
                let rrJson = "[" + s.rrIntervalsMs.map { String($0) }.joined(separator: ",") + "]"
                sqlite3_bind_int64(stmt, 1, s.timestampMs)
                sqlite3_bind_int64(stmt, 2, Int64(s.deviceTimestampUTC))
                sqlite3_bind_int(stmt, 3, Int32(s.seq))
                sqlite3_bind_int(stmt, 4, Int32(s.hrBpm))
                sqlite3_bind_text(stmt, 5, rrJson, -1, SQLITE_TRANSIENT)
                sqlite3_bind_int(stmt, 6, Int32(s.skinTempRaw))
                sqlite3_bind_double(stmt, 7, s.skinTempDeltaC)
                sqlite3_bind_double(stmt, 8, Double(s.accelX))
                sqlite3_bind_double(stmt, 9, Double(s.accelY))
                sqlite3_bind_double(stmt, 10, Double(s.accelZ))
                sqlite3_bind_double(stmt, 11, Double(s.gravityMag))
                sqlite3_bind_text(stmt, 12, s.syncedAtUTC, -1, SQLITE_TRANSIENT)

                let rc = sqlite3_step(stmt)
                if rc != SQLITE_DONE {
                    throw NSError(domain: "PulseDatabase", code: Int(rc), userInfo: [NSLocalizedDescriptionKey: lastErrorMessage()])
                }
                if sqlite3_changes(db) > 0 {
                    inserted += 1
                }
            }
            try execute("COMMIT;")
        } catch {
            try? execute("ROLLBACK;")
            throw error
        }
        return inserted
    }

    func updateSyncStatus(
        isSyncing: Bool,
        syncedCount: Int,
        lastSyncEpoch: Int64,
        rtcStatus: String,
        lastLog: String,
        updatedAtUTC: String
    ) {
        guard let db = db else { return }
        let sql = """
        INSERT INTO sync_status (id, is_syncing, synced_count, last_sync_epoch, rtc_status, last_log, updated_at_utc)
        VALUES (1, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET
            is_syncing = excluded.is_syncing,
            synced_count = excluded.synced_count,
            last_sync_epoch = excluded.last_sync_epoch,
            rtc_status = excluded.rtc_status,
            last_log = excluded.last_log,
            updated_at_utc = excluded.updated_at_utc;
        """
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else { return }
        defer { sqlite3_finalize(stmt) }
        sqlite3_bind_int(stmt, 1, isSyncing ? 1 : 0)
        sqlite3_bind_int(stmt, 2, Int32(syncedCount))
        sqlite3_bind_int64(stmt, 3, lastSyncEpoch)
        sqlite3_bind_text(stmt, 4, rtcStatus, -1, SQLITE_TRANSIENT)
        sqlite3_bind_text(stmt, 5, lastLog, -1, SQLITE_TRANSIENT)
        sqlite3_bind_text(stmt, 6, updatedAtUTC, -1, SQLITE_TRANSIENT)
        sqlite3_step(stmt)
    }

    func countHistoricalSamples() -> Int {
        guard let db = db else { return 0 }
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, "SELECT COUNT(*) FROM historical_samples;", -1, &stmt, nil) == SQLITE_OK else {
            return 0
        }
        defer { sqlite3_finalize(stmt) }
        return sqlite3_step(stmt) == SQLITE_ROW ? Int(sqlite3_column_int(stmt, 0)) : 0
    }
}
