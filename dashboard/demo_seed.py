"""
RawBeat Synthetic Demo Database Seeder
Populates isolated data/demo_rawbeat.sqlite and data/demo_rawbeat_app.sqlite
with 14 days of realistic synthetic telemetry for zero-hardware demos.
NEVER touches real data/naivo_pulse.sqlite or data/naivo_pulse_app.sqlite.
"""

from __future__ import annotations

import json
import math
import sqlite3
from datetime import datetime, timedelta, timezone
from pathlib import Path
import struct
import zlib


def _crc8(data: bytes) -> int:
    crc = 0
    for byte in data:
        crc ^= byte
        for _ in range(8):
            crc = ((crc << 1) ^ 0x07) & 0xFF if (crc & 0x80) else (crc << 1) & 0xFF
    return crc


def _build_0x28_hex(ts_unix: int, tick: int, bpm: int, rr_list: list[int]) -> str:
    payload = bytearray(20)
    payload[0] = 0x28
    payload[1] = 0x02
    struct.pack_into("<I", payload, 2, ts_unix)
    struct.pack_into("<H", payload, 6, tick & 0xFFFF)
    payload[8] = max(35, min(210, bpm))
    rr_trim = rr_list[:4]
    payload[9] = len(rr_trim)
    for idx, rr in enumerate(rr_trim):
        struct.pack_into("<H", payload, 10 + idx * 2, max(300, min(2000, rr)))
    payload[18] = 0x01
    payload[19] = 0x01

    length = len(payload) + 4
    length_bytes = struct.pack("<H", length)
    crc8_val = _crc8(length_bytes)
    crc32_val = zlib.crc32(payload) & 0xFFFFFFFF
    frame = bytes([0xAA]) + length_bytes + bytes([crc8_val]) + bytes(payload) + struct.pack("<I", crc32_val)
    return " ".join(f"{b:02X}" for b in frame)


def seed_demo_databases(demo_db_path: Path, demo_app_db_path: Path) -> None:
    demo_db_path.parent.mkdir(parents=True, exist_ok=True)
    # Recreate fresh every time so demo state is crisp and deterministic
    for p in (demo_db_path, demo_app_db_path):
        for suffix in ("", "-wal", "-shm"):
            target = Path(str(p) + suffix)
            if target.exists():
                target.unlink()

    now = datetime.now(timezone.utc)
    base_ts = int(now.timestamp()) - 180

    # --- 1. Synthetic Telemetry DB ---
    with sqlite3.connect(str(demo_db_path)) as conn:
        conn.execute("PRAGMA journal_mode = WAL;")
        conn.executescript(
            """
            CREATE TABLE sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                started_at_utc TEXT NOT NULL,
                ended_at_utc TEXT,
                device_name TEXT,
                manufacturer TEXT,
                battery_start INTEGER,
                battery_end INTEGER,
                notes TEXT
            );
            CREATE TABLE raw_packets (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id INTEGER NOT NULL,
                received_at_utc TEXT NOT NULL,
                characteristic_uuid TEXT NOT NULL,
                packet_type INTEGER,
                length INTEGER NOT NULL,
                crc_valid INTEGER NOT NULL,
                hex TEXT NOT NULL
            );
            CREATE TABLE hr_samples (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id INTEGER NOT NULL,
                received_at_utc TEXT NOT NULL,
                device_timestamp_utc INTEGER NOT NULL,
                sub_second_tick INTEGER NOT NULL,
                bpm INTEGER NOT NULL,
                rr_count INTEGER NOT NULL,
                status_byte_22 INTEGER NOT NULL,
                status_byte_23 INTEGER NOT NULL,
                UNIQUE(device_timestamp_utc, sub_second_tick)
            );
            CREATE TABLE rr_intervals (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                hr_sample_id INTEGER NOT NULL,
                device_timestamp_utc INTEGER NOT NULL,
                rr_index INTEGER NOT NULL,
                rr_ms INTEGER NOT NULL,
                is_valid_for_hrv INTEGER NOT NULL
            );
            """
        )

        # Insert a morning 42-minute Zone 2-4 training session TODAY so Day Strain is realistic (~12.4)
        morning_start = (now - timedelta(hours=4, minutes=42)).isoformat().replace("+00:00", "Z")
        morning_end = (now - timedelta(hours=4)).isoformat().replace("+00:00", "Z")
        mc = conn.execute(
            "INSERT INTO sessions (started_at_utc, ended_at_utc, device_name, manufacturer, battery_start, battery_end, notes) VALUES (?, ?, 'Demo Strap', 'RawBeat Synthetic', 93, 90, 'demo=true,morning_run');",
            (morning_start, morning_end),
        )
        msid = mc.lastrowid
        for k in range(504):  # 5s interval x 504 = 42 minutes
            dt = now - timedelta(hours=4, minutes=42) + timedelta(seconds=k * 5)
            phase = k / 504.0
            bpm_run = int(round(122.0 + 38.0 * math.sin(phase * math.pi) + 6.0 * math.sin(k * 0.15)))
            conn.execute(
                "INSERT OR IGNORE INTO hr_samples (session_id, received_at_utc, device_timestamp_utc, sub_second_tick, bpm, rr_count, status_byte_22, status_byte_23) VALUES (?, ?, ?, ?, ?, 0, 1, 1);",
                (msid, dt.isoformat().replace("+00:00", "Z"), int(dt.timestamp()), k * 100, bpm_run),
            )

        # Insert 1 active demo session covering last ~3 minutes with realistic HR/RR waves
        started_iso = (now - timedelta(seconds=180)).isoformat().replace("+00:00", "Z")
        cur = conn.execute(
            "INSERT INTO sessions (started_at_utc, ended_at_utc, device_name, manufacturer, battery_start, battery_end, notes) VALUES (?, NULL, 'Demo Strap', 'RawBeat Synthetic', 89, 88, 'demo=true');",
            (started_iso,),
        )
        sid = cur.lastrowid

        for i in range(180):
            ts_dt = now - timedelta(seconds=180 - i)
            ts_iso = ts_dt.isoformat().replace("+00:00", "Z")
            ts_unix = base_ts + i
            # Calm resting live HR wave (~54-62 bpm) with healthy parasympathetic HRV variation (~68-74 ms rMSSD)
            bpm = int(round(56.0 + 3.5 * math.sin(i * 0.22) + 1.5 * math.cos(i * 0.09)))
            base_rr = int(round(60000.0 / max(bpm, 45)))
            rr_delta = int(round(48.0 * (1 if i % 2 == 0 else -1) * (0.75 + 0.25 * math.sin(i * 0.4))))
            rr_list = [base_rr + rr_delta, base_rr - int(rr_delta * 0.6)]
            hex_frame = _build_0x28_hex(ts_unix, i * 1024, bpm, rr_list)

            conn.execute(
                "INSERT INTO raw_packets (session_id, received_at_utc, characteristic_uuid, packet_type, length, crc_valid, hex) VALUES (?, ?, '61080005-8D6D-82B8-614A-1C8CB0F8DCC6', 40, 28, 1, ?);",
                (sid, ts_iso, hex_frame),
            )
            h_cur = conn.execute(
                "INSERT INTO hr_samples (session_id, received_at_utc, device_timestamp_utc, sub_second_tick, bpm, rr_count, status_byte_22, status_byte_23) VALUES (?, ?, ?, ?, ?, ?, 1, 1);",
                (sid, ts_iso, ts_unix, i * 1024, bpm, len(rr_list)),
            )
            sample_id = h_cur.lastrowid
            for r_idx, rr_val in enumerate(rr_list):
                conn.execute(
                    "INSERT INTO rr_intervals (hr_sample_id, device_timestamp_utc, rr_index, rr_ms, is_valid_for_hrv) VALUES (?, ?, ?, ?, 1);",
                    (sample_id, ts_unix, r_idx, rr_val),
                )

        # Also add 2 completed sessions from yesterday & 2 days ago
        for days_ago, dur_min, avg_b, batt_s, batt_e in [(1, 42, 134, 96, 92), (2, 28, 74, 100, 96)]:
            st = (now - timedelta(days=days_ago, minutes=dur_min)).isoformat().replace("+00:00", "Z")
            en = (now - timedelta(days=days_ago)).isoformat().replace("+00:00", "Z")
            c = conn.execute(
                "INSERT INTO sessions (started_at_utc, ended_at_utc, device_name, manufacturer, battery_start, battery_end, notes) VALUES (?, ?, 'Demo Strap', 'RawBeat Synthetic', ?, ?, 'demo=true');",
                (st, en, batt_s, batt_e),
            )
            osid = c.lastrowid
            for j in range(60):
                dt = now - timedelta(days=days_ago, seconds=(60 - j) * 5)
                b = int(round(avg_b + 8 * math.sin(j * 0.2)))
                conn.execute(
                    "INSERT OR IGNORE INTO hr_samples (session_id, received_at_utc, device_timestamp_utc, sub_second_tick, bpm, rr_count, status_byte_22, status_byte_23) VALUES (?, ?, ?, ?, ?, 0, 1, 1);",
                    (osid, dt.isoformat().replace("+00:00", "Z"), int(dt.timestamp()), j * 500, b),
                )
        conn.commit()

    # --- 2. Synthetic App DB (14 days baseline + journal + breathe) ---
    with sqlite3.connect(str(demo_app_db_path)) as conn:
        conn.execute("PRAGMA journal_mode = WAL;")
        conn.executescript(
            """
            CREATE TABLE profile (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                display_name TEXT NOT NULL,
                age INTEGER NOT NULL,
                max_hr INTEGER NOT NULL,
                rhr_target INTEGER NOT NULL,
                sleep_need_hours REAL NOT NULL,
                weekly_z45_goal_min INTEGER NOT NULL,
                updated_at_utc TEXT NOT NULL
            );
            CREATE TABLE journal_entries (
                entry_date TEXT PRIMARY KEY,
                habits_json TEXT NOT NULL,
                notes TEXT NOT NULL,
                updated_at_utc TEXT NOT NULL
            );
            CREATE TABLE breathe_sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                started_at_utc TEXT NOT NULL,
                ended_at_utc TEXT NOT NULL,
                pattern TEXT NOT NULL,
                duration_sec INTEGER NOT NULL,
                pre_hr REAL,
                post_hr REAL,
                pre_rmssd REAL,
                post_rmssd REAL
            );
            CREATE TABLE imported_daily_metrics (
                metric_date TEXT PRIMARY KEY,
                source TEXT NOT NULL,
                recovery_pct REAL,
                hrv_rmssd REAL,
                rhr REAL,
                strain REAL,
                sleep_performance REAL,
                sleep_minutes REAL,
                respiratory_rate REAL,
                imported_at_utc TEXT NOT NULL
            );
            """
        )

        now_iso = now.isoformat().replace("+00:00", "Z")
        conn.execute(
            "INSERT INTO profile VALUES (1, 'Demo Athlete', 34, 184, 52, 8.0, 75, ?);",
            (now_iso,),
        )

        for i in range(14):
            d = (now - timedelta(days=13 - i)).strftime("%Y-%m-%d")
            is_today = i == 13
            rec = 78.0 if is_today else round(62.0 + 18.0 * math.sin(i * 0.7) + (i % 3) * 4.0, 1)
            hrv = 68.5 if is_today else round(58.0 + 14.0 * math.sin(i * 0.7), 1)
            rhr = 52.0 if is_today else round(54.0 - 3.0 * math.sin(i * 0.7), 1)
            strain = round(8.2 + (i % 5) * 2.05, 1)
            sleep_min = round(435.0 + 38.0 * math.cos(i * 0.5), 1)
            sleep_perf = min(100.0, round((sleep_min / 480.0) * 100.0, 1))
            resp = round(14.2 + 0.6 * math.sin(i * 0.4), 1)

            conn.execute(
                "INSERT INTO imported_daily_metrics VALUES (?, 'demo_synthetic', ?, ?, ?, ?, ?, ?, ?, ?);",
                (d, rec, hrv, rhr, strain, sleep_perf, sleep_min, resp, now_iso),
            )

            tags = []
            if i % 2 == 0:
                tags.extend(["hydrated", "reading", "cold_plunge"])
            else:
                tags.extend(["caffeine", "screen_before_bed", "late_meal"])
            if i % 3 == 0:
                tags.append("workout")
            if i in (3, 7, 11):
                tags.append("alcohol")
            if i in (1, 4, 8, 12):
                tags.append("sauna")
            conn.execute(
                "INSERT INTO journal_entries VALUES (?, ?, ?, ?);",
                (d, json.dumps(tags), "Synthetic demo day log." if i % 4 == 0 else "", now_iso),
            )

        conn.execute(
            "INSERT INTO breathe_sessions (started_at_utc, ended_at_utc, pattern, duration_sec, pre_hr, post_hr, pre_rmssd, post_rmssd) VALUES (?, ?, 'Resonant Coherence (4/6)', 180, 68.0, 59.0, 54.2, 69.8);",
            ((now - timedelta(hours=3)).isoformat().replace("+00:00", "Z"), (now - timedelta(hours=2, minutes=57)).isoformat().replace("+00:00", "Z")),
        )
        conn.commit()
