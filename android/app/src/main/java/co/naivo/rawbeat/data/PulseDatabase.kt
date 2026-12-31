package co.naivo.rawbeat.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import co.naivo.rawbeat.ble.FrameCodec
import co.naivo.rawbeat.ble.RealtimeSample
import java.io.File

class PulseDatabase(context: Context) :
    SQLiteOpenHelper(context, "rawbeat_pulse.sqlite", null, 1) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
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

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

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
