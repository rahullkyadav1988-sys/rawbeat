package co.naivo.rawbeat.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import co.naivo.rawbeat.ble.FrameCodec
import co.naivo.rawbeat.ble.HistoricalSample
import co.naivo.rawbeat.ble.RealtimeSample
import java.io.File
import java.time.Instant

data class StoredHrPoint(
    val timestampMs: Long,
    val hrBpm: Int,
    val rrIntervalsMs: List<Int>,
    val motionMag: Float,
    val skinTempDeltaC: Double,
)

data class UserProfile(
    val age: Int = 34,
    val weightKg: Double = 75.0,
    val sex: String = "male",
    val restingHr: Int = 56,
    val maxHr: Int = 186,
    val sleepNeedMin: Int = 480,
)

data class SleepEpochRow(
    val epochTsMs: Long,
    val stage: String, // AWAKE, LIGHT, DEEP_SWS, REM
    val hrBpm: Int,
    val hrvMs: Double,
    val motionScore: Double,
)

data class SleepSessionSummary(
    val id: Long = 0,
    val startMs: Long,
    val endMs: Long,
    val timeInBedMin: Int,
    val totalSleepMin: Int,
    val efficiencyPct: Double,
    val restorativePct: Double,
    val latencyMin: Int,
    val wakeEvents: Int,
    val performancePct: Double,
    val debtMin: Int,
    val consistencyPct: Double,
    val awakeMin: Int,
    val lightMin: Int,
    val deepMin: Int,
    val remMin: Int,
    val overnightRhr: Int,
    val lowestHr: Int,
    val avgHrvMs: Double,
    val respRateBrpm: Double,
    val skinTempDeltaC: Double,
    val isNap: Boolean,
    val epochs: List<SleepEpochRow> = emptyList(),
)

data class DailyMetricRow(
    val dateIso: String,
    val recoveryPct: Int,
    val strainScore: Double,
    val estKcal: Int,
    val avgHrvMs: Double,
    val rhrBpm: Int,
    val respRateBrpm: Double,
    val skinTempDeltaC: Double,
    val stressAvg: Double,
)

data class SmartAlarmConfig(
    val id: Int = 1,
    val mode: String = "EXACT", // EXACT, SLEEP_GOAL, IN_THE_GREEN
    val hour: Int = 7,
    val minute: Int = 0,
    val goalPct: Int = 85,
    val wakeWindowMin: Int = 60,
    val bypassSilent: Boolean = false,
    val enabled: Boolean = false,
)

data class JournalEntryRow(
    val entryDate: String,
    val habits: Set<String>,
    val notes: String,
    val updatedAtUtc: String,
)

class PulseDatabase(context: Context) :
    SQLiteOpenHelper(context, "rawbeat_pulse.sqlite", null, 2) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        createCoreTables(db)
        createV12Tables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        createCoreTables(db)
        createV12Tables(db)
    }

    private fun createCoreTables(db: SQLiteDatabase) {
        db.execSQL(
            """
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
            """.trimIndent()
        )
        db.execSQL(
            """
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
            """.trimIndent()
        )
        db.execSQL(
            """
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
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS rr_intervals (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                hr_sample_id INTEGER NOT NULL,
                device_timestamp_utc INTEGER NOT NULL,
                rr_index INTEGER NOT NULL,
                rr_ms INTEGER NOT NULL,
                is_valid_for_hrv INTEGER NOT NULL,
                FOREIGN KEY (hr_sample_id) REFERENCES hr_samples(id)
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS journal_entries (
                entry_date TEXT PRIMARY KEY,
                habits_json TEXT NOT NULL,
                notes TEXT NOT NULL,
                updated_at_utc TEXT NOT NULL
            );
            """.trimIndent()
        )
    }

    private fun createV12Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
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
            """.trimIndent()
        )
        db.execSQL(
            """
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
            """.trimIndent()
        )
        db.execSQL(
            """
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
            """.trimIndent()
        )
        db.execSQL(
            """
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
            """.trimIndent()
        )
        db.execSQL(
            """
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
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS user_profile (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                age INTEGER NOT NULL,
                weight_kg REAL NOT NULL,
                sex TEXT NOT NULL,
                resting_hr INTEGER NOT NULL,
                max_hr INTEGER NOT NULL,
                sleep_need_min INTEGER NOT NULL
            );
            """.trimIndent()
        )
    }

    fun createSession(startedAtUtc: String, deviceName: String?, batteryStart: Int?, notes: String?): Long {
        val cv = ContentValues().apply {
            put("started_at_utc", startedAtUtc)
            put("device_name", deviceName)
            put("battery_start", batteryStart)
            put("notes", notes)
        }
        return writableDatabase.insert("sessions", null, cv)
    }

    fun endSession(sessionId: Long, endedAtUtc: String, batteryEnd: Int?) {
        val cv = ContentValues().apply {
            put("ended_at_utc", endedAtUtc)
            if (batteryEnd != null) put("battery_end", batteryEnd)
        }
        writableDatabase.update("sessions", cv, "id = ?", arrayOf(sessionId.toString()))
    }

    fun insertRawPacket(
        sessionId: Long,
        receivedAtUtc: String,
        charUuid: String,
        packetType: Int?,
        length: Int,
        crcValid: Boolean,
        hex: String,
    ) {
        val cv = ContentValues().apply {
            put("session_id", sessionId)
            put("received_at_utc", receivedAtUtc)
            put("characteristic_uuid", charUuid)
            if (packetType != null) put("packet_type", packetType) else putNull("packet_type")
            put("length", length)
            put("crc_valid", if (crcValid) 1 else 0)
            put("hex", hex)
        }
        writableDatabase.insert("raw_packets", null, cv)
    }

    fun insertRealtimeSample(sessionId: Long, sample: RealtimeSample): Long {
        val cv = ContentValues().apply {
            put("session_id", sessionId)
            put("received_at_utc", sample.receivedAtUtc)
            put("device_timestamp_utc", sample.deviceTimestampUtc)
            put("sub_second_tick", sample.subSecondTick)
            put("bpm", sample.bpm)
            put("rr_count", sample.rrIntervalsMs.size)
            put("status_byte_22", sample.statusByte22)
            put("status_byte_23", sample.statusByte23)
        }
        val sampleId = writableDatabase.insertWithOnConflict("hr_samples", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        if (sampleId <= 0) return -1L
        sample.rrIntervalsMs.forEachIndexed { idx, rrMs ->
            val rrCv = ContentValues().apply {
                put("hr_sample_id", sampleId)
                put("device_timestamp_utc", sample.deviceTimestampUtc)
                put("rr_index", idx)
                put("rr_ms", rrMs)
                put("is_valid_for_hrv", if (FrameCodec.isValidRrForHrv(rrMs)) 1 else 0)
            }
            writableDatabase.insert("rr_intervals", null, rrCv)
        }
        return sampleId
    }

    /**
     * Atomically commits a batch of 0x2F historical records inside a single SQLite
     * transaction, deduplicated by timestamp_ms. Returns count of newly inserted rows.
     * Throws on failure so the BLE service never sends 0x17 trim ACK without a safe commit.
     */
    fun insertHistoricalBatch(samples: List<HistoricalSample>): Int {
        if (samples.isEmpty()) return 0
        val db = writableDatabase
        var inserted = 0
        db.beginTransaction()
        try {
            for (s in samples) {
                val cv = ContentValues().apply {
                    put("timestamp_ms", s.timestampMs)
                    put("device_timestamp_utc", s.deviceTimestampUtc)
                    put("seq", s.seq)
                    put("hr_bpm", s.hrBpm)
                    put("rr_json", s.rrIntervalsMs.joinToString(","))
                    put("skin_temp_raw", s.skinTempRaw)
                    put("skin_temp_delta_c", s.skinTempDeltaC)
                    put("accel_x", s.accelX)
                    put("accel_y", s.accelY)
                    put("accel_z", s.accelZ)
                    put("gravity_mag", s.gravityMag)
                    put("synced_at_utc", s.syncedAtUtc)
                }
                val rowId = db.insertWithOnConflict("historical_samples", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                if (rowId > 0L) inserted++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return inserted
    }

    fun getHistoricalCount(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM historical_samples;", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    fun getRecentCombinedSamples(sinceMs: Long): List<StoredHrPoint> {
        val out = ArrayList<StoredHrPoint>()
        readableDatabase.rawQuery(
            """
            SELECT timestamp_ms, hr_bpm, rr_json, gravity_mag, skin_temp_delta_c
            FROM historical_samples
            WHERE timestamp_ms >= ? AND hr_bpm > 0
            ORDER BY timestamp_ms ASC;
            """.trimIndent(),
            arrayOf(sinceMs.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val rrStr = c.getString(2).orEmpty()
                val rrList = if (rrStr.isBlank()) emptyList() else rrStr.split(",").mapNotNull { it.trim().toIntOrNull() }
                out.add(StoredHrPoint(c.getLong(0), c.getInt(1), rrList, c.getFloat(3), c.getDouble(4)))
            }
        }
        // Merge live 0x28 hr_samples for overnight connected wear
        val sinceSec = sinceMs / 1000L
        readableDatabase.rawQuery(
            """
            SELECT h.id, h.device_timestamp_utc, h.bpm, h.received_at_utc
            FROM hr_samples h
            WHERE h.device_timestamp_utc >= ? OR h.id > 0
            ORDER BY h.id DESC LIMIT 2400;
            """.trimIndent(),
            arrayOf(sinceSec.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val rawTs = c.getLong(1)
                val tsMs = if (rawTs >= FrameCodec.MIN_VALID_RTC_EPOCH) rawTs * 1000L else {
                    runCatching { Instant.parse(c.getString(3)).toEpochMilli() }.getOrDefault(0L)
                }
                if (tsMs >= sinceMs && c.getInt(2) > 0) {
                    out.add(StoredHrPoint(tsMs, c.getInt(2), emptyList(), 1.0f, 0.0))
                }
            }
        }
        return out.sortedBy { it.timestampMs }
    }

    fun upsertSleepSession(summary: SleepSessionSummary): Long {
        val db = writableDatabase
        var id = -1L
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("start_ms", summary.startMs)
                put("end_ms", summary.endMs)
                put("time_in_bed_min", summary.timeInBedMin)
                put("total_sleep_min", summary.totalSleepMin)
                put("efficiency_pct", summary.efficiencyPct)
                put("restorative_pct", summary.restorativePct)
                put("latency_min", summary.latencyMin)
                put("wake_events", summary.wakeEvents)
                put("performance_pct", summary.performancePct)
                put("debt_min", summary.debtMin)
                put("consistency_pct", summary.consistencyPct)
                put("awake_min", summary.awakeMin)
                put("light_min", summary.lightMin)
                put("deep_min", summary.deepMin)
                put("rem_min", summary.remMin)
                put("overnight_rhr", summary.overnightRhr)
                put("lowest_hr", summary.lowestHr)
                put("avg_hrv_ms", summary.avgHrvMs)
                put("resp_rate_brpm", summary.respRateBrpm)
                put("skin_temp_delta_c", summary.skinTempDeltaC)
                put("is_nap", if (summary.isNap) 1 else 0)
            }
            id = db.insertWithOnConflict("sleep_sessions", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            if (id > 0 && summary.epochs.isNotEmpty()) {
                db.delete("sleep_epochs", "session_id = ?", arrayOf(id.toString()))
                for (e in summary.epochs) {
                    val ec = ContentValues().apply {
                        put("session_id", id)
                        put("epoch_ts_ms", e.epochTsMs)
                        put("stage", e.stage)
                        put("hr_bpm", e.hrBpm)
                        put("hrv_ms", e.hrvMs)
                        put("motion_score", e.motionScore)
                    }
                    db.insertWithOnConflict("sleep_epochs", null, ec, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return id
    }

    fun getSleepSessions(limit: Int = 30): List<SleepSessionSummary> {
        val list = ArrayList<SleepSessionSummary>()
        readableDatabase.rawQuery(
            "SELECT * FROM sleep_sessions ORDER BY start_ms DESC LIMIT ?;",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val sid = c.getLong(c.getColumnIndexOrThrow("id"))
                val epochs = getSleepEpochs(sid)
                list.add(
                    SleepSessionSummary(
                        id = sid,
                        startMs = c.getLong(c.getColumnIndexOrThrow("start_ms")),
                        endMs = c.getLong(c.getColumnIndexOrThrow("end_ms")),
                        timeInBedMin = c.getInt(c.getColumnIndexOrThrow("time_in_bed_min")),
                        totalSleepMin = c.getInt(c.getColumnIndexOrThrow("total_sleep_min")),
                        efficiencyPct = c.getDouble(c.getColumnIndexOrThrow("efficiency_pct")),
                        restorativePct = c.getDouble(c.getColumnIndexOrThrow("restorative_pct")),
                        latencyMin = c.getInt(c.getColumnIndexOrThrow("latency_min")),
                        wakeEvents = c.getInt(c.getColumnIndexOrThrow("wake_events")),
                        performancePct = c.getDouble(c.getColumnIndexOrThrow("performance_pct")),
                        debtMin = c.getInt(c.getColumnIndexOrThrow("debt_min")),
                        consistencyPct = c.getDouble(c.getColumnIndexOrThrow("consistency_pct")),
                        awakeMin = c.getInt(c.getColumnIndexOrThrow("awake_min")),
                        lightMin = c.getInt(c.getColumnIndexOrThrow("light_min")),
                        deepMin = c.getInt(c.getColumnIndexOrThrow("deep_min")),
                        remMin = c.getInt(c.getColumnIndexOrThrow("rem_min")),
                        overnightRhr = c.getInt(c.getColumnIndexOrThrow("overnight_rhr")),
                        lowestHr = c.getInt(c.getColumnIndexOrThrow("lowest_hr")),
                        avgHrvMs = c.getDouble(c.getColumnIndexOrThrow("avg_hrv_ms")),
                        respRateBrpm = c.getDouble(c.getColumnIndexOrThrow("resp_rate_brpm")),
                        skinTempDeltaC = c.getDouble(c.getColumnIndexOrThrow("skin_temp_delta_c")),
                        isNap = c.getInt(c.getColumnIndexOrThrow("is_nap")) == 1,
                        epochs = epochs,
                    )
                )
            }
        }
        return list
    }

    private fun getSleepEpochs(sessionId: Long): List<SleepEpochRow> {
        val out = ArrayList<SleepEpochRow>()
        readableDatabase.rawQuery(
            "SELECT epoch_ts_ms, stage, hr_bpm, hrv_ms, motion_score FROM sleep_epochs WHERE session_id = ? ORDER BY epoch_ts_ms ASC;",
            arrayOf(sessionId.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(SleepEpochRow(c.getLong(0), c.getString(1), c.getInt(2), c.getDouble(3), c.getDouble(4)))
            }
        }
        return out
    }

    fun upsertDailyMetric(m: DailyMetricRow) {
        val cv = ContentValues().apply {
            put("date_iso", m.dateIso)
            put("recovery_pct", m.recoveryPct)
            put("strain_score", m.strainScore)
            put("est_kcal", m.estKcal)
            put("avg_hrv_ms", m.avgHrvMs)
            put("rhr_bpm", m.rhrBpm)
            put("resp_rate_brpm", m.respRateBrpm)
            put("skin_temp_delta_c", m.skinTempDeltaC)
            put("stress_avg", m.stressAvg)
        }
        writableDatabase.insertWithOnConflict("daily_metrics", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getDailyMetrics(limit: Int = 30): List<DailyMetricRow> {
        val out = ArrayList<DailyMetricRow>()
        readableDatabase.rawQuery(
            "SELECT date_iso, recovery_pct, strain_score, est_kcal, avg_hrv_ms, rhr_bpm, resp_rate_brpm, skin_temp_delta_c, stress_avg FROM daily_metrics ORDER BY date_iso DESC LIMIT ?;",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    DailyMetricRow(
                        c.getString(0), c.getInt(1), c.getDouble(2), c.getInt(3),
                        c.getDouble(4), c.getInt(5), c.getDouble(6), c.getDouble(7), c.getDouble(8),
                    )
                )
            }
        }
        return out.reversed()
    }

    fun saveJournalEntry(dateIso: String, habits: Set<String>, notes: String) {
        val cv = ContentValues().apply {
            put("entry_date", dateIso)
            put("habits_json", habits.sorted().joinToString(","))
            put("notes", notes)
            put("updated_at_utc", Instant.now().toString())
        }
        writableDatabase.insertWithOnConflict("journal_entries", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getJournalEntries(): List<JournalEntryRow> {
        val out = ArrayList<JournalEntryRow>()
        readableDatabase.rawQuery(
            "SELECT entry_date, habits_json, notes, updated_at_utc FROM journal_entries ORDER BY entry_date DESC;",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val raw = c.getString(1).orEmpty().trim().removePrefix("[").removeSuffix("]")
                val set = if (raw.isBlank()) emptySet() else raw.split(",").map { it.trim().trim('"') }.filter { it.isNotEmpty() }.toSet()
                out.add(JournalEntryRow(c.getString(0), set, c.getString(2).orEmpty(), c.getString(3).orEmpty()))
            }
        }
        return out
    }

    fun saveSmartAlarm(cfg: SmartAlarmConfig) {
        val cv = ContentValues().apply {
            put("id", cfg.id)
            put("mode", cfg.mode)
            put("hour", cfg.hour)
            put("minute", cfg.minute)
            put("goal_pct", cfg.goalPct)
            put("wake_window_min", cfg.wakeWindowMin)
            put("bypass_silent", if (cfg.bypassSilent) 1 else 0)
            put("enabled", if (cfg.enabled) 1 else 0)
            put("updated_at_utc", Instant.now().toString())
        }
        writableDatabase.insertWithOnConflict("smart_alarms", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadSmartAlarm(id: Int = 1): SmartAlarmConfig =
        readableDatabase.rawQuery(
            "SELECT id, mode, hour, minute, goal_pct, wake_window_min, bypass_silent, enabled FROM smart_alarms WHERE id = ?;",
            arrayOf(id.toString()),
        ).use { c ->
            if (c.moveToFirst()) {
                SmartAlarmConfig(
                    id = c.getInt(0),
                    mode = c.getString(1),
                    hour = c.getInt(2),
                    minute = c.getInt(3),
                    goalPct = c.getInt(4),
                    wakeWindowMin = c.getInt(5),
                    bypassSilent = c.getInt(6) == 1,
                    enabled = c.getInt(7) == 1,
                )
            } else SmartAlarmConfig()
        }

    fun loadUserProfile(): UserProfile =
        readableDatabase.rawQuery(
            "SELECT age, weight_kg, sex, resting_hr, max_hr, sleep_need_min FROM user_profile WHERE id = 1;",
            null,
        ).use { c ->
            if (c.moveToFirst()) {
                UserProfile(c.getInt(0), c.getDouble(1), c.getString(2), c.getInt(3), c.getInt(4), c.getInt(5))
            } else UserProfile()
        }

    fun saveUserProfile(p: UserProfile) {
        val cv = ContentValues().apply {
            put("id", 1)
            put("age", p.age)
            put("weight_kg", p.weightKg)
            put("sex", p.sex)
            put("resting_hr", p.restingHr)
            put("max_hr", p.maxHr)
            put("sleep_need_min", p.sleepNeedMin)
        }
        writableDatabase.insertWithOnConflict("user_profile", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun exportHrCsv(context: Context): File {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file = File(exportDir, "rawbeat_hr_export.csv")
        val sb = StringBuilder("id,session_id,received_at_utc,device_timestamp_utc,bpm,rr_count\n")
        readableDatabase.rawQuery(
            "SELECT id, session_id, received_at_utc, device_timestamp_utc, bpm, rr_count FROM hr_samples ORDER BY id ASC;",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                sb.append("${c.getLong(0)},${c.getLong(1)},${c.getString(2)},${c.getLong(3)},${c.getInt(4)},${c.getInt(5)}\n")
            }
        }
        sb.append("\n# historical_samples (0x2F)\ntimestamp_ms,device_timestamp_utc,seq,hr_bpm,skin_temp_delta_c,gravity_mag\n")
        readableDatabase.rawQuery(
            "SELECT timestamp_ms, device_timestamp_utc, seq, hr_bpm, skin_temp_delta_c, gravity_mag FROM historical_samples ORDER BY timestamp_ms ASC;",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                sb.append("${c.getLong(0)},${c.getLong(1)},${c.getInt(2)},${c.getInt(3)},${c.getDouble(4)},${c.getFloat(5)}\n")
            }
        }
        file.writeText(sb.toString())
        return file
    }

    fun exportDatabaseCopy(context: Context): File {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val out = File(exportDir, "rawbeat_pulse.sqlite")
        val src = context.getDatabasePath("rawbeat_pulse.sqlite")
        if (src.exists()) src.copyTo(out, overwrite = true) else out.writeBytes(ByteArray(0))
        return out
    }
}
