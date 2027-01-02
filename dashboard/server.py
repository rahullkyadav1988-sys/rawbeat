#!/usr/bin/env python3
"""
NAIVO PULSE - Complete Local Biometric Command Center Server
Serves dashboard/public/ on http://127.0.0.1:8765.
- Raw telemetry DB (../data/naivo_pulse.sqlite) is opened strictly READ-ONLY (mode=ro, WAL).
- App user DB (../data/naivo_pulse_app.sqlite) stores Profile, Journal, Breathe sessions, & Imported CSV baselines.
"""

from __future__ import annotations

import csv
import html
import io
import json
import mimetypes
import os
import sqlite3
import sys
import tempfile
from collections import defaultdict
from datetime import datetime, timedelta, timezone
from http import HTTPStatus
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from urllib.parse import parse_qs, quote, urlparse

DASHBOARD_DIR = Path(__file__).resolve().parent
if str(DASHBOARD_DIR) not in sys.path:
    sys.path.insert(0, str(DASHBOARD_DIR))

import analytics  # noqa: E402
import demo_seed  # noqa: E402
import inspect_history_capture  # noqa: E402
import sleep_metrics  # noqa: E402

HOST = "127.0.0.1"
PORT = int(os.environ.get("RAWBEAT_PORT", os.environ.get("NAIVO_PULSE_PORT", "8765")))
DEMO_MODE = False

ROOT_DIR = DASHBOARD_DIR.parent
PUBLIC_DIR = DASHBOARD_DIR / "public"
DATA_DIR = (ROOT_DIR / "data").resolve()
DB_PATH = DATA_DIR / "naivo_pulse.sqlite"
APP_DB_PATH = DATA_DIR / "naivo_pulse_app.sqlite"

ALLOWED_JOURNAL_TAGS = [
    "caffeine",
    "alcohol",
    "late_meal",
    "hydrated",
    "workout",
    "cold_plunge",
    "sauna",
    "reading",
    "screen_before_bed",
    "stressed",
    "travel",
    "supplements",
]


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def open_readonly_db() -> sqlite3.Connection:
    if not DB_PATH.exists():
        raise FileNotFoundError(f"Database not found at {DB_PATH}")
    uri = f"file:{quote(str(DB_PATH))}?mode=ro"
    conn = sqlite3.connect(uri, uri=True, timeout=3.0)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA query_only = ON;")
    conn.execute("PRAGMA busy_timeout = 3000;")
    return conn


def _table_columns(conn: sqlite3.Connection, table_name: str) -> set[str]:
    rows = conn.execute(f"PRAGMA table_info({table_name});").fetchall()
    return {str(r["name"]) for r in rows}


def open_app_db() -> sqlite3.Connection:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(APP_DB_PATH), timeout=3.0)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode = WAL;")
    conn.execute("PRAGMA busy_timeout = 3000;")

    conn.execute(
        """
        CREATE TABLE IF NOT EXISTS profile (
            id INTEGER PRIMARY KEY CHECK (id = 1),
            display_name TEXT NOT NULL DEFAULT 'Athlete',
            age INTEGER NOT NULL DEFAULT 38,
            max_hr INTEGER NOT NULL DEFAULT 181,
            rhr_target INTEGER NOT NULL DEFAULT 55,
            sleep_need_hours REAL NOT NULL DEFAULT 8.0,
            weekly_z45_goal_min INTEGER NOT NULL DEFAULT 75,
            updated_at_utc TEXT NOT NULL
        );
        """
    )
    # Safe migrations from earlier MVP schema
    p_cols = _table_columns(conn, "profile")
    if "age" not in p_cols:
        conn.execute("ALTER TABLE profile ADD COLUMN age INTEGER NOT NULL DEFAULT 38;")
    if "rhr_target" not in p_cols:
        conn.execute("ALTER TABLE profile ADD COLUMN rhr_target INTEGER NOT NULL DEFAULT 55;")
        if "resting_hr_target" in p_cols:
            conn.execute("UPDATE profile SET rhr_target = resting_hr_target;")
    if "weekly_z45_goal_min" not in p_cols:
        conn.execute("ALTER TABLE profile ADD COLUMN weekly_z45_goal_min INTEGER NOT NULL DEFAULT 75;")

    conn.execute(
        """
        CREATE TABLE IF NOT EXISTS journal_entries (
            entry_date TEXT PRIMARY KEY,
            habits_json TEXT NOT NULL DEFAULT '[]',
            notes TEXT NOT NULL DEFAULT '',
            updated_at_utc TEXT NOT NULL
        );
        """
    )
    j_cols = _table_columns(conn, "journal_entries")
    if "date" in j_cols and "entry_date" not in j_cols:
        # Migrate legacy journal_entries table cleanly
        legacy = conn.execute("SELECT date, tags_json, note, updated_at_utc FROM journal_entries;").fetchall()
        conn.execute("DROP TABLE journal_entries;")
        conn.execute(
            """
            CREATE TABLE journal_entries (
                entry_date TEXT PRIMARY KEY,
                habits_json TEXT NOT NULL DEFAULT '[]',
                notes TEXT NOT NULL DEFAULT '',
                updated_at_utc TEXT NOT NULL
            );
            """
        )
        for r in legacy:
            conn.execute(
                "INSERT OR REPLACE INTO journal_entries (entry_date, habits_json, notes, updated_at_utc) VALUES (?, ?, ?, ?);",
                (r["date"], r["tags_json"], r["note"], r["updated_at_utc"]),
            )

    conn.execute(
        """
        CREATE TABLE IF NOT EXISTS breathe_sessions (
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
        """
    )

    conn.execute(
        """
        CREATE TABLE IF NOT EXISTS imported_daily_metrics (
            metric_date TEXT PRIMARY KEY,
            source TEXT NOT NULL DEFAULT 'csv_import',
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

    # RawBeat v1.2 mirrored telemetry & sleep suite tables
    conn.execute(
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
        """
    )
    conn.execute(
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
        """
    )
    conn.execute(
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
        """
    )
    conn.execute(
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
        """
    )
    conn.execute(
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
        """
    )
    conn.execute(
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
        """
    )

    if conn.execute("SELECT id FROM profile WHERE id = 1;").fetchone() is None:
        conn.execute(
            """
            INSERT INTO profile (id, display_name, age, max_hr, rhr_target, sleep_need_hours, weekly_z45_goal_min, updated_at_utc)
            VALUES (1, 'Athlete', 38, ?, 55, 8.0, 75, ?);
            """,
            (analytics.tanaka_max_hr(38), utc_now_iso()),
        )
    conn.commit()
    return conn


def fetch_profile() -> dict[str, Any]:
    with open_app_db() as conn:
        row = conn.execute("SELECT * FROM profile WHERE id = 1;").fetchone()
        age = int(row["age"])
        max_hr = int(row["max_hr"])
        return {
            "display_name": row["display_name"],
            "age": age,
            "max_hr": max_hr,
            "tanaka_max_hr": analytics.tanaka_max_hr(age),
            "rhr_target": int(row["rhr_target"]),
            "resting_hr_target": int(row["rhr_target"]),
            "sleep_need_hours": float(row["sleep_need_hours"]),
            "weekly_z45_goal_min": int(row["weekly_z45_goal_min"]),
            "updated_at_utc": row["updated_at_utc"],
        }


def save_profile(payload: dict[str, Any]) -> dict[str, Any]:
    current = fetch_profile()
    display_name = (str(payload.get("display_name", current["display_name"])).strip() or "Athlete")[:60]

    age = int(payload.get("age", current["age"]))
    if not (12 <= age <= 100):
        raise ValueError("age must be between 12 and 100")

    if "max_hr" in payload and payload["max_hr"] not in (None, ""):
        max_hr = int(payload["max_hr"])
    else:
        max_hr = analytics.tanaka_max_hr(age)
    if not (120 <= max_hr <= 230):
        raise ValueError("max_hr must be between 120 and 230 bpm")

    rhr_raw = payload.get("rhr_target", payload.get("resting_hr_target", current["rhr_target"]))
    rhr_target = int(rhr_raw)
    if not (30 <= rhr_target <= 120):
        raise ValueError("rhr_target must be between 30 and 120 bpm")

    sleep_need_hours = round(float(payload.get("sleep_need_hours", current["sleep_need_hours"])), 2)
    if not (4.0 <= sleep_need_hours <= 12.0):
        raise ValueError("sleep_need_hours must be between 4.0 and 12.0 hours")

    weekly_z45_goal_min = int(payload.get("weekly_z45_goal_min", current["weekly_z45_goal_min"]))
    if not (10 <= weekly_z45_goal_min <= 600):
        raise ValueError("weekly_z45_goal_min must be between 10 and 600 minutes")

    updated = utc_now_iso()
    with open_app_db() as conn:
        conn.execute(
            """
            UPDATE profile
            SET display_name = ?, age = ?, max_hr = ?, rhr_target = ?,
                sleep_need_hours = ?, weekly_z45_goal_min = ?, updated_at_utc = ?
            WHERE id = 1;
            """,
            (display_name, age, max_hr, rhr_target, sleep_need_hours, weekly_z45_goal_min, updated),
        )
        conn.commit()
    return fetch_profile()


def fetch_journal(date_str: str | None = None) -> dict[str, Any]:
    target_date = date_str or datetime.now(timezone.utc).strftime("%Y-%m-%d")
    with open_app_db() as conn:
        row = conn.execute(
            "SELECT entry_date, habits_json, notes, updated_at_utc FROM journal_entries WHERE entry_date = ?;",
            (target_date,),
        ).fetchone()
        recent_rows = conn.execute(
            "SELECT entry_date, habits_json, notes, updated_at_utc FROM journal_entries ORDER BY entry_date DESC LIMIT 60;"
        ).fetchall()

    entry = {
        "date": target_date,
        "tags": json.loads(row["habits_json"]) if row else [],
        "note": row["notes"] if row else "",
        "updated_at_utc": row["updated_at_utc"] if row else None,
    }
    history = [
        {
            "date": r["entry_date"],
            "tags": json.loads(r["habits_json"]),
            "note": r["notes"],
            "updated_at_utc": r["updated_at_utc"],
        }
        for r in recent_rows
    ]
    return {
        "entry": entry,
        "available_tags": ALLOWED_JOURNAL_TAGS,
        "logged_days": len(history),
        "history": history,
    }


def save_journal(payload: dict[str, Any]) -> dict[str, Any]:
    date_str = str(payload.get("date") or datetime.now(timezone.utc).strftime("%Y-%m-%d")).strip()
    datetime.strptime(date_str, "%Y-%m-%d")
    raw_tags = payload.get("tags", payload.get("habits", []))
    if not isinstance(raw_tags, list):
        raise ValueError("tags must be a list")
    clean_tags = sorted({str(t) for t in raw_tags if str(t) in ALLOWED_JOURNAL_TAGS})
    note = str(payload.get("note", payload.get("notes", ""))).strip()[:1000]
    updated = utc_now_iso()

    with open_app_db() as conn:
        conn.execute(
            """
            INSERT INTO journal_entries (entry_date, habits_json, notes, updated_at_utc)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(entry_date) DO UPDATE SET
                habits_json = excluded.habits_json,
                notes = excluded.notes,
                updated_at_utc = excluded.updated_at_utc;
            """,
            (date_str, json.dumps(clean_tags), note, updated),
        )
        conn.commit()
    return fetch_journal(date_str)


def fetch_breathe_sessions() -> dict[str, Any]:
    with open_app_db() as conn:
        rows = conn.execute(
            "SELECT * FROM breathe_sessions ORDER BY id DESC LIMIT 30;"
        ).fetchall()
        sessions = [dict(r) for r in rows]
        return {"count": len(sessions), "sessions": sessions}


def save_breathe_session(payload: dict[str, Any]) -> dict[str, Any]:
    pattern = str(payload.get("pattern", "Resonant 4/6")).strip()[:60]
    duration_sec = int(payload.get("duration_sec", 120))
    if not (15 <= duration_sec <= 3600):
        raise ValueError("duration_sec must be between 15 and 3600")
    started = str(payload.get("started_at_utc") or utc_now_iso())
    ended = str(payload.get("ended_at_utc") or utc_now_iso())

    def opt_float(val: Any) -> float | None:
        if val is None or val == "":
            return None
        return round(float(val), 1)

    with open_app_db() as conn:
        cur = conn.execute(
            """
            INSERT INTO breathe_sessions (started_at_utc, ended_at_utc, pattern, duration_sec, pre_hr, post_hr, pre_rmssd, post_rmssd)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?);
            """,
            (
                started,
                ended,
                pattern,
                duration_sec,
                opt_float(payload.get("pre_hr")),
                opt_float(payload.get("post_hr")),
                opt_float(payload.get("pre_rmssd")),
                opt_float(payload.get("post_rmssd")),
            ),
        )
        conn.commit()
        row = conn.execute("SELECT * FROM breathe_sessions WHERE id = ?;", (cur.lastrowid,)).fetchone()
        return {"session": dict(row)}


def import_csv_metrics(csv_text: str) -> dict[str, Any]:
    reader = csv.DictReader(io.StringIO(csv_text.strip()))
    if not reader.fieldnames:
        raise ValueError("CSV is empty or missing header row")

    def pick(row: dict[str, Any], keys: list[str]) -> str | None:
        lower = {k.strip().lower(): v for k, v in row.items() if k}
        for key in keys:
            val = lower.get(key)
            if val is not None and str(val).strip() != "":
                return str(val).strip()
        return None

    def to_float(raw: str | None) -> float | None:
        if raw is None:
            return None
        try:
            return float(raw.replace("%", "").strip())
        except ValueError:
            return None

    imported = 0
    skipped = 0
    now_iso = utc_now_iso()

    with open_app_db() as conn:
        for row in reader:
            raw_date = pick(row, ["date", "metric_date", "cycle start time", "wake onset", "sleep onset"])
            if not raw_date:
                skipped += 1
                continue
            date_token = raw_date[:10]
            try:
                datetime.strptime(date_token, "%Y-%m-%d")
            except ValueError:
                skipped += 1
                continue

            recovery = to_float(pick(row, ["recovery", "recovery_pct", "recovery score %", "recovery score"]))
            hrv = to_float(pick(row, ["hrv", "hrv_rmssd", "heart rate variability (ms)", "heart rate variability"]))
            rhr = to_float(pick(row, ["rhr", "resting heart rate (bpm)", "resting heart rate"]))
            strain = to_float(pick(row, ["strain", "day strain"]))
            sleep_perf = to_float(pick(row, ["sleep_performance", "sleep performance %", "sleep performance"]))
            sleep_min = to_float(pick(row, ["sleep_minutes", "asleep duration (min)", "sleep duration (min)"]))
            resp = to_float(pick(row, ["respiratory_rate", "respiratory rate (rpm)", "respiratory rate"]))

            if all(v is None for v in (recovery, hrv, rhr, strain, sleep_perf, sleep_min, resp)):
                skipped += 1
                continue

            conn.execute(
                """
                INSERT INTO imported_daily_metrics
                    (metric_date, source, recovery_pct, hrv_rmssd, rhr, strain, sleep_performance, sleep_minutes, respiratory_rate, imported_at_utc)
                VALUES (?, 'csv_import', ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(metric_date) DO UPDATE SET
                    recovery_pct = COALESCE(excluded.recovery_pct, imported_daily_metrics.recovery_pct),
                    hrv_rmssd = COALESCE(excluded.hrv_rmssd, imported_daily_metrics.hrv_rmssd),
                    rhr = COALESCE(excluded.rhr, imported_daily_metrics.rhr),
                    strain = COALESCE(excluded.strain, imported_daily_metrics.strain),
                    sleep_performance = COALESCE(excluded.sleep_performance, imported_daily_metrics.sleep_performance),
                    sleep_minutes = COALESCE(excluded.sleep_minutes, imported_daily_metrics.sleep_minutes),
                    respiratory_rate = COALESCE(excluded.respiratory_rate, imported_daily_metrics.respiratory_rate),
                    imported_at_utc = excluded.imported_at_utc;
                """,
                (date_token, recovery, hrv, rhr, strain, sleep_perf, sleep_min, resp, now_iso),
            )
            imported += 1
        conn.commit()

    return {"imported": imported, "skipped": skipped}


def _fetch_imported_map() -> dict[str, dict[str, Any]]:
    with open_app_db() as conn:
        rows = conn.execute("SELECT * FROM imported_daily_metrics ORDER BY metric_date ASC;").fetchall()
        return {str(r["metric_date"]): dict(r) for r in rows}


def short_uuid(uuid: str | None) -> str:
    if not uuid:
        return "--"
    if uuid.startswith("6108") and len(uuid) >= 8:
        return uuid[4:8]
    return uuid[:8]


def fetch_today() -> dict[str, Any]:
    profile = fetch_profile()
    max_hr = int(profile["max_hr"])
    sleep_need_hours = float(profile["sleep_need_hours"])
    weekly_goal_min = int(profile["weekly_z45_goal_min"])
    imported_map = _fetch_imported_map()
    today_prefix = datetime.now(timezone.utc).strftime("%Y-%m-%d")

    if not DB_PATH.exists():
        sleep = analytics.detect_overnight_sleep([], sleep_need_hours=sleep_need_hours, imported_sleep=imported_map.get(today_prefix))
        strain = analytics.compute_zones_and_strain([], max_hr=max_hr, rhr=None)
        recovery = analytics.compute_recovery(None, None, [], [], 0, 7)
        return {
            "demo_mode": DEMO_MODE,
            "ble_status": "Scanning for BLE strap...",
            "date": today_prefix,
            "profile": profile,
            "is_recording": False,
            "recovery": recovery,
            "strain": strain,
            "sleep": sleep,
            "weekly_healthspan": {"zone45_minutes": 0.0, "goal_minutes": weekly_goal_min, "pct": 0.0},
            "health_monitor": {
                "live_bpm": None, "live_timestamp": None, "rhr": None, "rhr_flag": "calibrating",
                "hrv_rmssd": None, "hrv_flag": "calibrating", "hrv_sdnn": None, "overall_flag": "calibrating",
                "respiratory_rate": None, "battery": None, "crc_pct": None,
                "crc_valid_packets": 0, "total_packets": 0, "sensor_status": None,
                "rr_count_latest": 0, "rr_locked": False,
            },
            "stress_series": [],
        }

    with open_readonly_db() as conn:
        latest_sample = conn.execute("SELECT * FROM hr_samples ORDER BY id DESC LIMIT 1;").fetchone()
        latest_session = conn.execute("SELECT * FROM sessions ORDER BY id DESC LIMIT 1;").fetchone()
        pkt_stats = conn.execute(
            """
            SELECT COUNT(*) AS total_packets,
                   COALESCE(SUM(CASE WHEN crc_valid = 1 THEN 1 ELSE 0 END), 0) AS crc_valid_packets
            FROM raw_packets;
            """
        ).fetchone()

        today_prefix = datetime.now(timezone.utc).strftime("%Y-%m-%d")
        day_samples = conn.execute(
            "SELECT * FROM hr_samples WHERE substr(received_at_utc, 1, 10) = ? ORDER BY id ASC;",
            (today_prefix,),
        ).fetchall()
        data_date = today_prefix
        if not day_samples and latest_sample is not None:
            data_date = str(latest_sample["received_at_utc"])[:10]
            day_samples = conn.execute(
                "SELECT * FROM hr_samples WHERE substr(received_at_utc, 1, 10) = ? ORDER BY id ASC;",
                (data_date,),
            ).fetchall()

        week_cutoff = (datetime.now(timezone.utc) - timedelta(days=6)).strftime("%Y-%m-%d")
        week_samples = conn.execute(
            "SELECT received_at_utc, bpm FROM hr_samples WHERE substr(received_at_utc, 1, 10) >= ? ORDER BY id ASC;",
            (week_cutoff,),
        ).fetchall()

        all_samples_for_sleep = conn.execute(
            "SELECT received_at_utc, bpm FROM hr_samples ORDER BY id ASC LIMIT 20000;"
        ).fetchall()

        native_days = conn.execute(
            "SELECT COUNT(DISTINCT substr(received_at_utc, 1, 10)) AS days FROM hr_samples;"
        ).fetchone()

        rr_rows: list[sqlite3.Row] = []
        if latest_sample is not None:
            cutoff_ts = int(latest_sample["device_timestamp_utc"]) - 60
            rr_rows = conn.execute(
                """
                SELECT hr_sample_id, device_timestamp_utc, rr_index, rr_ms, is_valid_for_hrv
                FROM rr_intervals
                WHERE device_timestamp_utc >= ?
                ORDER BY device_timestamp_utc ASC, hr_sample_id ASC, rr_index ASC
                LIMIT 120;
                """,
                (cutoff_ts,),
            ).fetchall()

    hrv = analytics.compute_hrv_from_rows(rr_rows)
    imported_today = imported_map.get(data_date)
    rhr_obs = min((int(s["bpm"]) for s in day_samples), default=None)
    if rhr_obs is None and imported_today and imported_today.get("rhr") is not None:
        rhr_obs = round(float(imported_today["rhr"]))

    strain = analytics.compute_zones_and_strain(day_samples, max_hr=max_hr, rhr=rhr_obs)
    week_strain = analytics.compute_zones_and_strain(week_samples, max_hr=max_hr, rhr=rhr_obs)
    sleep = analytics.detect_overnight_sleep(
        all_samples_for_sleep,
        sleep_need_hours=sleep_need_hours,
        imported_sleep=imported_today,
    )

    baseline_hrvs = [float(v["hrv_rmssd"]) for v in imported_map.values() if v.get("hrv_rmssd") is not None]
    baseline_rhrs = [float(v["rhr"]) for v in imported_map.values() if v.get("rhr") is not None]
    all_dates = set(imported_map.keys())
    if day_samples:
        all_dates.add(data_date)
    baseline_days = max(len(all_dates), int(native_days["days"]) if native_days else 0)

    current_hrv = hrv["rmssd_ms"]
    if current_hrv is None and imported_today and imported_today.get("hrv_rmssd") is not None:
        current_hrv = float(imported_today["hrv_rmssd"])

    recovery = analytics.compute_recovery(
        hrv_rmssd=current_hrv,
        rhr=rhr_obs,
        baseline_hrvs=baseline_hrvs,
        baseline_rhrs=baseline_rhrs,
        baseline_days_ready=baseline_days,
        baseline_days_required=7,
    )

    total_packets = int(pkt_stats["total_packets"]) if pkt_stats else 0
    crc_valid_packets = int(pkt_stats["crc_valid_packets"]) if pkt_stats else 0
    crc_pct = round((crc_valid_packets / total_packets) * 100.0, 1) if total_packets > 0 else None

    battery_pct: int | None = None
    is_active = False
    if latest_session is not None:
        battery_pct = (
            latest_session["battery_end"]
            if latest_session["battery_end"] is not None
            else latest_session["battery_start"]
        )
        if latest_session["ended_at_utc"] is None:
            if latest_sample is not None:
                sample_dt = analytics.parse_iso_utc(latest_sample["received_at_utc"])
                if sample_dt is not None:
                    is_active = (datetime.now(timezone.utc) - sample_dt).total_seconds() < 15.0
            else:
                is_active = True

    stress_series: list[dict[str, Any]] = []
    if day_samples:
        bucket_sec = 10 if len(day_samples) <= 300 else 60
        buckets: dict[int, list[int]] = defaultdict(list)
        bucket_iso: dict[int, str] = {}
        for s in day_samples:
            dt = analytics.parse_iso_utc(s["received_at_utc"])
            if dt is None:
                continue
            b = int(dt.timestamp()) // bucket_sec * bucket_sec
            buckets[b].append(int(s["bpm"]))
            bucket_iso[b] = s["received_at_utc"]
        base_hr = float(rhr_obs) if rhr_obs is not None else 60.0
        for b in sorted(buckets.keys()):
            vals = buckets[b]
            avg = sum(vals) / len(vals)
            stress_series.append(
                {
                    "timestamp": bucket_iso[b],
                    "avg_bpm": round(avg, 1),
                    "stress": round(min(3.0, max(0.0, (avg - base_hr) / 25.0)), 2),
                    "samples": len(vals),
                }
            )

    rhr_flag = analytics.compute_anomaly_flag(rhr_obs, recovery["rhr_baseline"], higher_is_worse=True)
    hrv_flag = analytics.compute_anomaly_flag(current_hrv, recovery["hrv_baseline"], higher_is_worse=False)
    overall_flag = "elevated" if ("elevated" in (rhr_flag, hrv_flag)) else ("in_range" if "in_range" in (rhr_flag, hrv_flag) else "calibrating")

    return {
        "demo_mode": DEMO_MODE,
        "date": data_date,
        "profile": profile,
        "is_recording": is_active,
        "recovery": recovery,
        "strain": strain,
        "sleep": sleep,
        "weekly_healthspan": {
            "zone45_minutes": week_strain["zone45_minutes"],
            "goal_minutes": weekly_goal_min,
            "pct": min(100.0, round((week_strain["zone45_minutes"] / max(weekly_goal_min, 1)) * 100.0, 1)),
        },
        "health_monitor": {
            "live_bpm": int(latest_sample["bpm"]) if latest_sample else None,
            "live_timestamp": latest_sample["received_at_utc"] if latest_sample else None,
            "rhr": rhr_obs,
            "rhr_flag": rhr_flag,
            "hrv_rmssd": current_hrv,
            "hrv_flag": hrv_flag,
            "hrv_sdnn": hrv["sdnn_ms"],
            "overall_flag": overall_flag,
            "respiratory_rate": imported_today.get("respiratory_rate") if imported_today else None,
            "battery": battery_pct,
            "crc_pct": crc_pct,
            "crc_valid_packets": crc_valid_packets,
            "total_packets": total_packets,
            "sensor_status": (
                f"0x{int(latest_sample['status_byte_22']):02X}/0x{int(latest_sample['status_byte_23']):02X}"
                if latest_sample
                else None
            ),
            "rr_count_latest": int(latest_sample["rr_count"]) if latest_sample else 0,
            "rr_locked": hrv["valid_rr_count"] >= 5,
        },
        "stress_series": stress_series,
    }


def fetch_trends(days: int) -> dict[str, Any]:
    safe_days = 30 if days >= 30 else 7
    profile = fetch_profile()
    max_hr = int(profile["max_hr"])
    imported_map = _fetch_imported_map()
    cutoff = (datetime.now(timezone.utc) - timedelta(days=safe_days - 1)).strftime("%Y-%m-%d")

    by_day: dict[str, list[sqlite3.Row]] = defaultdict(list)
    rr_by_day: dict[str, list[sqlite3.Row]] = defaultdict(list)
    if DB_PATH.exists():
        with open_readonly_db() as conn:
            rows = conn.execute(
                "SELECT * FROM hr_samples WHERE substr(received_at_utc, 1, 10) >= ? ORDER BY id ASC;",
                (cutoff,),
            ).fetchall()
            rr_rows_all = conn.execute(
                """
                SELECT h.received_at_utc, r.device_timestamp_utc, r.rr_index, r.rr_ms, r.is_valid_for_hrv
                FROM rr_intervals r
                JOIN hr_samples h ON h.id = r.hr_sample_id
                WHERE substr(h.received_at_utc, 1, 10) >= ?
                ORDER BY r.device_timestamp_utc ASC, r.hr_sample_id ASC, r.rr_index ASC;
                """,
                (cutoff,),
            ).fetchall()
        for r in rows:
            by_day[str(r["received_at_utc"])[:10]].append(r)
        for r in rr_rows_all:
            rr_by_day[str(r["received_at_utc"])[:10]].append(r)

    series = []
    days_with_data = 0
    for i in range(safe_days):
        d = (datetime.now(timezone.utc) - timedelta(days=safe_days - 1 - i)).strftime("%Y-%m-%d")
        day_rows = by_day.get(d, [])
        imp = imported_map.get(d)
        if day_rows:
            days_with_data += 1
            bpms = [int(r["bpm"]) for r in day_rows]
            strain_info = analytics.compute_zones_and_strain(day_rows, max_hr=max_hr, rhr=min(bpms))
            hrv_info = analytics.compute_hrv_from_rows(rr_by_day.get(d, []))
            series.append(
                {
                    "date": d,
                    "avg_hr": round(sum(bpms) / len(bpms), 1),
                    "min_hr": min(bpms),
                    "max_hr": max(bpms),
                    "hrv_rmssd": hrv_info["rmssd_ms"] if hrv_info["rmssd_ms"] is not None else (imp.get("hrv_rmssd") if imp else None),
                    "strain": strain_info["score"] if strain_info["score"] > 0 else (imp.get("strain") if imp else 0.0),
                    "recovery_pct": imp.get("recovery_pct") if imp else None,
                    "sleep_minutes": imp.get("sleep_minutes") if imp else None,
                    "sample_count": len(day_rows),
                    "source": "native+csv" if imp else "native",
                }
            )
        elif imp:
            days_with_data += 1
            series.append(
                {
                    "date": d,
                    "avg_hr": imp.get("rhr"),
                    "min_hr": imp.get("rhr"),
                    "max_hr": None,
                    "hrv_rmssd": imp.get("hrv_rmssd"),
                    "strain": imp.get("strain"),
                    "recovery_pct": imp.get("recovery_pct"),
                    "sleep_minutes": imp.get("sleep_minutes"),
                    "sample_count": 0,
                    "source": "csv_import",
                }
            )
        else:
            series.append(
                {
                    "date": d,
                    "avg_hr": None,
                    "min_hr": None,
                    "max_hr": None,
                    "hrv_rmssd": None,
                    "strain": None,
                    "recovery_pct": None,
                    "sleep_minutes": None,
                    "sample_count": 0,
                    "source": None,
                }
            )

    return {
        "days": safe_days,
        "days_with_data": days_with_data,
        "baseline_days_required": 7,
        "series": series,
    }


def fetch_insights() -> dict[str, Any]:
    journal = fetch_journal()
    trends = fetch_trends(30)
    by_date = {item["date"]: item for item in trends["series"]}
    correlations = analytics.compute_habit_correlations(
        journal_rows=journal["history"],
        daily_metrics_by_date=by_date,
        allowed_tags=ALLOWED_JOURNAL_TAGS,
        min_count=5,
    )
    return {
        "logged_days": journal["logged_days"],
        "min_required_per_bucket": 5,
        "correlations": correlations,
    }


def fetch_overview() -> dict[str, Any]:
    if not DB_PATH.exists():
        return {
            "ble_status": "Scanning for BLE strap...",
            "latest_sample": None,
            "latest_session": None,
            "battery_pct": None,
            "total_packets": 0,
            "crc_valid_packets": 0,
            "crc_valid_pct": None,
            "total_samples": 0,
            "total_rr_intervals": 0,
            "total_sessions": 0,
            "hrv": {"rmssd_ms": None, "sdnn_ms": None, "valid_rr_count": 0},
            "db_path": str(DB_PATH),
        }
    with open_readonly_db() as conn:
        latest_sample = conn.execute("SELECT * FROM hr_samples ORDER BY id DESC LIMIT 1;").fetchone()
        latest_session = conn.execute("SELECT * FROM sessions ORDER BY id DESC LIMIT 1;").fetchone()
        pkt_stats = conn.execute(
            """
            SELECT COUNT(*) AS total_packets,
                   COALESCE(SUM(CASE WHEN crc_valid = 1 THEN 1 ELSE 0 END), 0) AS crc_valid_packets
            FROM raw_packets;
            """
        ).fetchone()
        sample_count_row = conn.execute("SELECT COUNT(*) AS cnt FROM hr_samples;").fetchone()
        rr_total_row = conn.execute("SELECT COUNT(*) AS cnt FROM rr_intervals;").fetchone()
        session_count_row = conn.execute("SELECT COUNT(*) AS cnt FROM sessions;").fetchone()

        rr_rows: list[sqlite3.Row] = []
        if latest_sample is not None:
            cutoff_ts = int(latest_sample["device_timestamp_utc"]) - 60
            rr_rows = conn.execute(
                """
                SELECT hr_sample_id, device_timestamp_utc, rr_index, rr_ms, is_valid_for_hrv
                FROM rr_intervals
                WHERE device_timestamp_utc >= ?
                ORDER BY device_timestamp_utc ASC, hr_sample_id ASC, rr_index ASC
                LIMIT 120;
                """,
                (cutoff_ts,),
            ).fetchall()

        hrv = analytics.compute_hrv_from_rows(rr_rows)
        total_packets = int(pkt_stats["total_packets"]) if pkt_stats else 0
        crc_valid_packets = int(pkt_stats["crc_valid_packets"]) if pkt_stats else 0
        crc_pct = round((crc_valid_packets / total_packets) * 100.0, 1) if total_packets > 0 else None

        battery_pct = None
        is_active = False
        session_info = None
        if latest_session is not None:
            battery_pct = (
                latest_session["battery_end"]
                if latest_session["battery_end"] is not None
                else latest_session["battery_start"]
            )
            if latest_session["ended_at_utc"] is None:
                if latest_sample is not None:
                    sample_dt = analytics.parse_iso_utc(latest_sample["received_at_utc"])
                    if sample_dt is not None:
                        is_active = (datetime.now(timezone.utc) - sample_dt).total_seconds() < 15.0
                else:
                    is_active = True
            session_info = dict(latest_session)
            session_info["is_active"] = is_active

        return {
            "latest_sample": dict(latest_sample) if latest_sample else None,
            "latest_session": session_info,
            "battery_pct": battery_pct,
            "total_packets": total_packets,
            "crc_valid_packets": crc_valid_packets,
            "crc_valid_pct": crc_pct,
            "total_samples": int(sample_count_row["cnt"]) if sample_count_row else 0,
            "total_rr_intervals": int(rr_total_row["cnt"]) if rr_total_row else 0,
            "total_sessions": int(session_count_row["cnt"]) if session_count_row else 0,
            "hrv": hrv,
            "db_path": str(DB_PATH),
        }


def fetch_live(since_id: int | None, limit: int) -> dict[str, Any]:
    safe_limit = max(1, min(limit, 1000))
    if not DB_PATH.exists():
        return {"count": 0, "last_id": since_id or 0, "samples": [], "ble_status": "Scanning for BLE strap..."}
    with open_readonly_db() as conn:
        if since_id is not None and since_id > 0:
            rows = conn.execute(
                "SELECT * FROM hr_samples WHERE id > ? ORDER BY id ASC LIMIT ?;",
                (since_id, safe_limit),
            ).fetchall()
        else:
            rows = list(
                reversed(
                    conn.execute("SELECT * FROM hr_samples ORDER BY id DESC LIMIT ?;", (safe_limit,)).fetchall()
                )
            )
        rr_by_sample: dict[int, list[dict[str, Any]]] = {}
        if rows:
            sample_ids = [int(r["id"]) for r in rows]
            placeholders = ",".join("?" for _ in sample_ids)
            rr_rows = conn.execute(
                f"SELECT hr_sample_id, rr_index, rr_ms, is_valid_for_hrv FROM rr_intervals WHERE hr_sample_id IN ({placeholders}) ORDER BY hr_sample_id ASC, rr_index ASC;",
                sample_ids,
            ).fetchall()
            for rr in rr_rows:
                rr_by_sample.setdefault(int(rr["hr_sample_id"]), []).append(
                    {"rr_index": rr["rr_index"], "rr_ms": rr["rr_ms"], "is_valid_for_hrv": bool(rr["is_valid_for_hrv"])}
                )
        samples = []
        for r in rows:
            item = dict(r)
            item["rr_intervals"] = rr_by_sample.get(int(r["id"]), [])
            samples.append(item)
        return {"count": len(samples), "last_id": samples[-1]["id"] if samples else (since_id or 0), "samples": samples}


def fetch_sessions() -> dict[str, Any]:
    if not DB_PATH.exists():
        return {"count": 0, "sessions": []}
    with open_readonly_db() as conn:
        rows = conn.execute(
            """
            SELECT s.id, s.started_at_utc, s.ended_at_utc, s.device_name, s.manufacturer,
                   s.battery_start, s.battery_end, s.notes,
                   COUNT(h.id) AS sample_count, MIN(h.bpm) AS min_bpm,
                   ROUND(AVG(h.bpm), 1) AS avg_bpm, MAX(h.bpm) AS max_bpm,
                   COALESCE(SUM(h.rr_count), 0) AS rr_count
            FROM sessions s
            LEFT JOIN hr_samples h ON h.session_id = s.id
            GROUP BY s.id
            ORDER BY s.id DESC;
            """
        ).fetchall()
        sessions = []
        for r in rows:
            start_dt = analytics.parse_iso_utc(r["started_at_utc"])
            end_dt = analytics.parse_iso_utc(r["ended_at_utc"])
            duration_s = round(max((end_dt - start_dt).total_seconds(), 0.0), 1) if start_dt and end_dt else None
            item = dict(r)
            item["duration_seconds"] = duration_s
            item["sample_count"] = int(r["sample_count"])
            item["rr_count"] = int(r["rr_count"])
            sessions.append(item)
        return {"count": len(sessions), "sessions": sessions}


def fetch_session_detail(session_id: int) -> dict[str, Any] | None:
    with open_readonly_db() as conn:
        s = conn.execute("SELECT * FROM sessions WHERE id = ?;", (session_id,)).fetchone()
        if s is None:
            return None
        stats = conn.execute(
            "SELECT COUNT(*) AS sample_count, MIN(bpm) AS min_bpm, ROUND(AVG(bpm), 1) AS avg_bpm, MAX(bpm) AS max_bpm, COALESCE(SUM(rr_count), 0) AS rr_count FROM hr_samples WHERE session_id = ?;",
            (session_id,),
        ).fetchone()
        pkt_stats = conn.execute(
            "SELECT COUNT(*) AS total_packets, COALESCE(SUM(CASE WHEN crc_valid = 1 THEN 1 ELSE 0 END), 0) AS crc_valid_packets FROM raw_packets WHERE session_id = ?;",
            (session_id,),
        ).fetchone()
        hr_rows = conn.execute("SELECT * FROM hr_samples WHERE session_id = ? ORDER BY id ASC;", (session_id,)).fetchall()
        rr_rows = conn.execute(
            "SELECT r.hr_sample_id, r.device_timestamp_utc, r.rr_index, r.rr_ms, r.is_valid_for_hrv FROM rr_intervals r JOIN hr_samples h ON h.id = r.hr_sample_id WHERE h.session_id = ? ORDER BY r.device_timestamp_utc ASC, r.hr_sample_id ASC, r.rr_index ASC;",
            (session_id,),
        ).fetchall()
        rr_by_sample: dict[int, list[dict[str, Any]]] = {}
        for rr in rr_rows:
            rr_by_sample.setdefault(int(rr["hr_sample_id"]), []).append(
                {"rr_index": rr["rr_index"], "rr_ms": rr["rr_ms"], "is_valid_for_hrv": bool(rr["is_valid_for_hrv"])}
            )
        start_dt = analytics.parse_iso_utc(s["started_at_utc"])
        end_dt = analytics.parse_iso_utc(s["ended_at_utc"])
        duration_s = round(max((end_dt - start_dt).total_seconds(), 0.0), 1) if start_dt and end_dt else None
        total_pkts = int(pkt_stats["total_packets"]) if pkt_stats else 0
        crc_ok = int(pkt_stats["crc_valid_packets"]) if pkt_stats else 0
        session_obj = dict(s)
        session_obj.update(
            {
                "duration_seconds": duration_s,
                "sample_count": int(stats["sample_count"]) if stats else 0,
                "min_bpm": stats["min_bpm"] if stats else None,
                "avg_bpm": stats["avg_bpm"] if stats else None,
                "max_bpm": stats["max_bpm"] if stats else None,
                "rr_count": int(stats["rr_count"]) if stats else 0,
                "total_packets": total_pkts,
                "crc_valid_packets": crc_ok,
                "crc_valid_pct": round((crc_ok / total_pkts) * 100.0, 1) if total_pkts > 0 else None,
            }
        )
        samples = [dict(r, rr_intervals=rr_by_sample.get(int(r["id"]), [])) for r in hr_rows]
        return {"session": session_obj, "hrv": analytics.compute_hrv_from_rows(rr_rows), "samples": samples}


def fetch_raw_packets(limit: int, type_filter: str | None = None) -> dict[str, Any]:
    safe_limit = max(1, min(limit, 500))
    if not DB_PATH.exists():
        return {"count": 0, "packets": []}
    with open_readonly_db() as conn:
        if type_filter and type_filter.lower() != "all":
            target_type = int(type_filter, 16) if type_filter.lower().startswith("0x") else int(type_filter)
            rows = conn.execute(
                "SELECT * FROM raw_packets WHERE packet_type = ? ORDER BY id DESC LIMIT ?;",
                (target_type, safe_limit),
            ).fetchall()
        else:
            rows = conn.execute(
                "SELECT * FROM raw_packets ORDER BY id DESC LIMIT ?;",
                (safe_limit,),
            ).fetchall()
        packets = [
            {
                "id": r["id"],
                "session_id": r["session_id"],
                "received_at_utc": r["received_at_utc"],
                "characteristic_uuid": r["characteristic_uuid"],
                "characteristic_short": short_uuid(r["characteristic_uuid"]),
                "packet_type": f"0x{int(r['packet_type']):02X}" if r["packet_type"] is not None else None,
                "length": r["length"],
                "crc_valid": bool(r["crc_valid"]),
                "hex": r["hex"],
            }
            for r in rows
        ]
        return {"count": len(packets), "packets": packets}


def fetch_history_probe() -> dict[str, Any]:
    if not inspect_history_capture.CAPTURE_PATH.exists():
        return {"available": False, "message": "No history probe capture found yet."}
    info = inspect_history_capture.inspect_capture()
    return {
        "available": True,
        "capture_file": info["capture_file"],
        "total_packets": info["total_packets"],
        "crc_valid_packets": info["crc_valid_packets"],
        "type_counts": info["type_counts"],
        "packets_2f": [
            {
                "line": p["line"],
                "timestamp": p["timestamp"],
                "length": p["length"],
                "subtype": p["byte5_subtype"],
                "crcValid": p["crcValid"],
                "candidate_timestamps": p["timestamps"],
                "hex": p["hex"],
            }
            for p in info["packets_2f"]
        ],
        "packets_31": [
            {
                "line": p["line"],
                "timestamp": p["timestamp"],
                "length": p["length"],
                "subtype": p["byte5_subtype"],
                "crcValid": p["crcValid"],
                "candidate_timestamps": p["timestamps"],
            }
            for p in info["packets_31"]
        ],
    }


def fetch_v12_overview(preview_sleep: bool = False) -> dict[str, Any]:
    profile = fetch_profile()
    merged_hist: dict[int, dict[str, Any]] = {}
    sync_status = {
        "is_syncing": False,
        "synced_count": 0,
        "last_sync_epoch": 0,
        "rtc_status": "UNKNOWN",
        "last_log": "No 0x2F sync logged yet",
        "updated_at_utc": None,
    }

    # 1. Read historical_samples, hr_samples fallback & sync_status from raw BLE DB (read-only if exists)
    if DB_PATH.exists():
        try:
            with open_readonly_db() as rconn:
                tables = {
                    str(r[0])
                    for r in rconn.execute("SELECT name FROM sqlite_master WHERE type='table';").fetchall()
                }
                if "historical_samples" in tables:
                    for r in rconn.execute("SELECT * FROM historical_samples ORDER BY timestamp_ms ASC;").fetchall():
                        d = dict(r)
                        merged_hist[int(d["timestamp_ms"])] = d
                if "hr_samples" in tables:
                    for r in rconn.execute("SELECT device_timestamp_utc, sub_second_tick, bpm, rr_count FROM hr_samples ORDER BY id DESC LIMIT 12000;").fetchall():
                        ts_sec = int(r["device_timestamp_utc"] or 0)
                        if ts_sec <= 0:
                            continue
                        ts_ms = ts_sec * 1000 + int(r["sub_second_tick"] or 0)
                        if ts_ms not in merged_hist:
                            merged_hist[ts_ms] = {
                                "timestamp_ms": ts_ms,
                                "device_timestamp_utc": ts_sec,
                                "seq": int(r["sub_second_tick"] or 0),
                                "hr_bpm": int(r["bpm"] or 0),
                                "rr_json": "[]",
                                "skin_temp_raw": 0,
                                "skin_temp_delta_c": 0.0,
                                "accel_x": 0.0,
                                "accel_y": 0.0,
                                "accel_z": 0.0,
                                "gravity_mag": 0.0,
                            }
                if "sync_status" in tables:
                    row = rconn.execute("SELECT * FROM sync_status WHERE id = 1;").fetchone()
                    if row is not None:
                        sync_status = {
                            "is_syncing": bool(row["is_syncing"]),
                            "synced_count": int(row["synced_count"]),
                            "last_sync_epoch": int(row["last_sync_epoch"]),
                            "rtc_status": str(row["rtc_status"]),
                            "last_log": str(row["last_log"]),
                            "updated_at_utc": row["updated_at_utc"],
                        }
        except sqlite3.Error:
            pass

    # 2. Merge historical_samples & read persisted v1.2 tables from app DB
    with open_app_db() as conn:
        for r in conn.execute("SELECT * FROM historical_samples ORDER BY timestamp_ms ASC;").fetchall():
            d = dict(r)
            merged_hist[int(d["timestamp_ms"])] = d
        db_sleeps = [dict(r) for r in conn.execute("SELECT * FROM sleep_sessions ORDER BY start_ms DESC LIMIT 14;").fetchall()]
        db_epochs_map: dict[int, list[dict[str, Any]]] = defaultdict(list)
        if db_sleeps:
            sids = [int(s["id"]) for s in db_sleeps]
            ph = ",".join("?" for _ in sids)
            for er in conn.execute(
                f"SELECT * FROM sleep_epochs WHERE session_id IN ({ph}) ORDER BY epoch_ts_ms ASC;",
                sids,
            ).fetchall():
                db_epochs_map[int(er["session_id"])].append(dict(er))
        db_daily = [dict(r) for r in conn.execute("SELECT * FROM daily_metrics ORDER BY date_iso DESC LIMIT 30;").fetchall()]
        alarms = [dict(r) for r in conn.execute("SELECT * FROM smart_alarms ORDER BY id ASC;").fetchall()]
        journal = [dict(r) for r in conn.execute("SELECT * FROM journal_entries ORDER BY entry_date DESC LIMIT 30;").fetchall()]

    hist_list = [merged_hist[k] for k in sorted(merged_hist.keys())]
    computed = sleep_metrics.analyze_historical_samples(hist_list, profile=profile)

    # Prefer imported/persisted sleep_sessions if present, else computed from merged samples
    sleeps = db_sleeps if db_sleeps else computed["sleep_sessions"]
    epochs_by_session = dict(db_epochs_map) if db_sleeps else computed["sleep_epochs_by_session"]
    if preview_sleep:
        demo_sess, demo_eps = sleep_metrics.build_demo_sleep_preview()
        sleeps = [demo_sess]
        epochs_by_session = {int(demo_sess["id"]): demo_eps}
    daily = db_daily if db_daily else list(reversed(computed["daily_metrics"]))
    latest_sleep = sleeps[0] if sleeps else None
    latest_epochs = epochs_by_session.get(int(latest_sleep["id"]), []) if latest_sleep else []

    if sync_status["synced_count"] == 0 and len(hist_list) > 0:
        sync_status["synced_count"] = len(hist_list)

    return {
        "version": "1.2.0",
        "preview_sleep": preview_sleep,
        "historical_samples_count": len(hist_list),
        "sync_status": sync_status,
        "baselines_7d": computed["baselines_7d"],
        "sleep_planner": computed["sleep_planner"],
        "sleep_sessions": sleeps,
        "sleep_diagnostic_reason": computed.get("diagnostic_reason"),
        "latest_sleep_epochs": latest_epochs,
        "daily_metrics": daily,
        "smart_alarms": alarms,
        "journal_entries": journal,
    }


def import_android_sqlite_bytes(raw_bytes: bytes) -> dict[str, Any]:
    if len(raw_bytes) < 100 or not raw_bytes.startswith(b"SQLite format 3\x00"):
        raise ValueError("Uploaded file is not a valid SQLite 3 database.")

    counts = {
        "historical_samples": 0,
        "sleep_sessions": 0,
        "sleep_epochs": 0,
        "daily_metrics": 0,
        "journal_entries": 0,
    }

    with tempfile.NamedTemporaryFile(suffix=".sqlite", delete=True) as tmp:
        tmp.write(raw_bytes)
        tmp.flush()

        src_uri = f"file:{quote(tmp.name)}?mode=ro"
        with sqlite3.connect(src_uri, uri=True, timeout=3.0) as src:
            src.row_factory = sqlite3.Row
            src_tables = {
                str(r[0])
                for r in src.execute("SELECT name FROM sqlite_master WHERE type='table';").fetchall()
            }

            with open_app_db() as dst:
                if "historical_samples" in src_tables:
                    src_cols = _table_columns(src, "historical_samples")
                    for r in src.execute("SELECT * FROM historical_samples;").fetchall():
                        d = dict(r)
                        ts_ms = int(d.get("timestamp_ms") or d.get("timestampMs") or 0)
                        if ts_ms <= 0:
                            continue
                        cur = dst.execute(
                            """
                            INSERT OR IGNORE INTO historical_samples (
                                timestamp_ms, device_timestamp_utc, seq, hr_bpm, rr_json,
                                skin_temp_raw, skin_temp_delta_c, accel_x, accel_y, accel_z,
                                gravity_mag, synced_at_utc
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                            """,
                            (
                                ts_ms,
                                int(d.get("device_timestamp_utc") or (ts_ms // 1000)),
                                int(d.get("seq") or 0),
                                int(d.get("hr_bpm") or d.get("bpm") or 0),
                                str(d.get("rr_json") or "[]"),
                                int(d.get("skin_temp_raw") or 0),
                                float(d.get("skin_temp_delta_c") or 0.0),
                                float(d.get("accel_x") or 0.0),
                                float(d.get("accel_y") or 0.0),
                                float(d.get("accel_z") or 0.0),
                                float(d.get("gravity_mag") or 0.0),
                                str(d.get("synced_at_utc") or utc_now_iso()) if "synced_at_utc" in src_cols else utc_now_iso(),
                            ),
                        )
                        counts["historical_samples"] += cur.rowcount

                session_id_map: dict[int, int] = {}
                if "sleep_sessions" in src_tables:
                    for r in src.execute("SELECT * FROM sleep_sessions;").fetchall():
                        d = dict(r)
                        start_ms = int(d.get("start_ms") or 0)
                        if start_ms <= 0:
                            continue
                        old_id = int(d["id"]) if "id" in d else -1
                        dst.execute(
                            """
                            INSERT OR IGNORE INTO sleep_sessions (
                                start_ms, end_ms, time_in_bed_min, total_sleep_min,
                                efficiency_pct, restorative_pct, latency_min, wake_events,
                                performance_pct, debt_min, consistency_pct,
                                awake_min, light_min, deep_min, rem_min,
                                overnight_rhr, lowest_hr, avg_hrv_ms, resp_rate_brpm,
                                skin_temp_delta_c, is_nap
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                            """,
                            (
                                start_ms,
                                int(d.get("end_ms") or start_ms),
                                int(d.get("time_in_bed_min") or 0),
                                int(d.get("total_sleep_min") or 0),
                                float(d.get("efficiency_pct") or 0.0),
                                float(d.get("restorative_pct") or 0.0),
                                int(d.get("latency_min") or 0),
                                int(d.get("wake_events") or 0),
                                float(d.get("performance_pct") or 0.0),
                                int(d.get("debt_min") or 0),
                                float(d.get("consistency_pct") or 0.0),
                                int(d.get("awake_min") or 0),
                                int(d.get("light_min") or 0),
                                int(d.get("deep_min") or 0),
                                int(d.get("rem_min") or 0),
                                int(d.get("overnight_rhr") or 0),
                                int(d.get("lowest_hr") or 0),
                                float(d.get("avg_hrv_ms") or 0.0),
                                float(d.get("resp_rate_brpm") or 0.0),
                                float(d.get("skin_temp_delta_c") or 0.0),
                                int(d.get("is_nap") or 0),
                            ),
                        )
                        mapped = dst.execute("SELECT id FROM sleep_sessions WHERE start_ms = ?;", (start_ms,)).fetchone()
                        if mapped:
                            session_id_map[old_id] = int(mapped[0])
                            counts["sleep_sessions"] += 1

                if "sleep_epochs" in src_tables and session_id_map:
                    for r in src.execute("SELECT * FROM sleep_epochs;").fetchall():
                        d = dict(r)
                        old_sid = int(d.get("session_id") or -1)
                        new_sid = session_id_map.get(old_sid)
                        if not new_sid:
                            continue
                        cur = dst.execute(
                            """
                            INSERT OR IGNORE INTO sleep_epochs (session_id, epoch_ts_ms, stage, hr_bpm, hrv_ms, motion_score)
                            VALUES (?, ?, ?, ?, ?, ?);
                            """,
                            (
                                new_sid,
                                int(d.get("epoch_ts_ms") or 0),
                                str(d.get("stage") or "LIGHT"),
                                int(d.get("hr_bpm") or 0),
                                float(d.get("hrv_ms") or 0.0),
                                float(d.get("motion_score") or 0.0),
                            ),
                        )
                        counts["sleep_epochs"] += cur.rowcount

                if "daily_metrics" in src_tables:
                    for r in src.execute("SELECT * FROM daily_metrics;").fetchall():
                        d = dict(r)
                        date_iso = str(d.get("date_iso") or "").strip()
                        if not date_iso:
                            continue
                        cur = dst.execute(
                            """
                            INSERT OR REPLACE INTO daily_metrics (
                                date_iso, recovery_pct, strain_score, est_kcal,
                                avg_hrv_ms, rhr_bpm, resp_rate_brpm, skin_temp_delta_c, stress_avg
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?);
                            """,
                            (
                                date_iso,
                                int(d.get("recovery_pct") or 0),
                                float(d.get("strain_score") or 0.0),
                                int(d.get("est_kcal") or 0),
                                float(d.get("avg_hrv_ms") or 0.0),
                                int(d.get("rhr_bpm") or 0),
                                float(d.get("resp_rate_brpm") or 0.0),
                                float(d.get("skin_temp_delta_c") or 0.0),
                                float(d.get("stress_avg") or 0.0),
                            ),
                        )
                        counts["daily_metrics"] += cur.rowcount

                if "journal_entries" in src_tables:
                    for r in src.execute("SELECT * FROM journal_entries;").fetchall():
                        d = dict(r)
                        entry_date = str(d.get("entry_date") or d.get("date") or "").strip()
                        if not entry_date:
                            continue
                        habits = d.get("habits_json") or d.get("tags_json") or "[]"
                        notes = d.get("notes") or d.get("note") or ""
                        updated = d.get("updated_at_utc") or utc_now_iso()
                        cur = dst.execute(
                            """
                            INSERT OR REPLACE INTO journal_entries (entry_date, habits_json, notes, updated_at_utc)
                            VALUES (?, ?, ?, ?);
                            """,
                            (entry_date, str(habits), str(notes), str(updated)),
                        )
                        counts["journal_entries"] += cur.rowcount

                dst.commit()

    return {"ok": True, "imported": counts}


def do_export_v12_csv() -> str:
    ov = fetch_v12_overview()
    buf = io.StringIO()
    writer = csv.writer(buf)
    writer.writerow(["date_iso", "recovery_pct", "strain_score", "est_kcal", "avg_hrv_ms", "rhr_bpm", "resp_rate_brpm", "skin_temp_delta_c", "stress_avg"])
    for d in ov["daily_metrics"]:
        writer.writerow([
            d.get("date_iso"), d.get("recovery_pct"), d.get("strain_score"),
            d.get("est_kcal"), d.get("avg_hrv_ms"), d.get("rhr_bpm"),
            d.get("resp_rate_brpm"), d.get("skin_temp_delta_c"), d.get("stress_avg"),
        ])
    return buf.getvalue()


def build_export_csv(days: int) -> str:
    trends = fetch_trends(days)
    buf = io.StringIO()
    writer = csv.writer(buf)
    writer.writerow(["date", "avg_hr", "min_hr", "max_hr", "hrv_rmssd", "strain", "recovery_pct", "sleep_minutes", "sample_count", "source"])
    for row in trends["series"]:
        writer.writerow([
            row["date"], row["avg_hr"], row["min_hr"], row["max_hr"],
            row["hrv_rmssd"], row["strain"], row["recovery_pct"], row["sleep_minutes"],
            row["sample_count"], row["source"] or "",
        ])
    return buf.getvalue()


def build_printable_report_html(days: int) -> str:
    today = fetch_today()
    trends = fetch_trends(days)
    sessions = fetch_sessions()["sessions"]
    prof = today["profile"]
    rec = today["recovery"]
    st = today["strain"]
    hm = today["health_monitor"]

    rows_html = "".join(
        f"<tr><td>{html.escape(r['date'])}</td><td>{r['avg_hr'] if r['avg_hr'] is not None else '--'}</td>"
        f"<td>{r['min_hr'] if r['min_hr'] is not None else '--'}</td><td>{r['max_hr'] if r['max_hr'] is not None else '--'}</td>"
        f"<td>{r['hrv_rmssd'] if r['hrv_rmssd'] is not None else '--'}</td>"
        f"<td>{r['strain'] if r['strain'] is not None else '--'}</td><td>{r['sample_count']}</td></tr>"
        for r in trends["series"]
        if r["sample_count"] > 0 or r["recovery_pct"] is not None or r["hrv_rmssd"] is not None
    ) or "<tr><td colspan='7'>No recorded days in this window.</td></tr>"

    sess_html = "".join(
        f"<tr><td>#{s['id']}</td><td>{html.escape(str(s['started_at_utc']))}</td><td>{s['sample_count']}</td>"
        f"<td>{s['min_bpm'] or '--'} / {s['avg_bpm'] or '--'} / {s['max_bpm'] or '--'}</td>"
        f"<td>{s['battery_start'] or '--'}% &rarr; {s['battery_end'] or '--'}%</td></tr>"
        for s in sessions[:10]
    ) or "<tr><td colspan='5'>No sessions recorded yet.</td></tr>"

    return f"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8" />
<title>RawBeat Health Report ({days}D)</title>
<style>
  body {{ font-family: -apple-system, BlinkMacSystemFont, "Inter", sans-serif; color: #111827; max-width: 860px; margin: 32px auto; padding: 0 24px; }}
  header {{ display: flex; justify-content: space-between; align-items: baseline; border-bottom: 2px solid #111827; padding-bottom: 12px; margin-bottom: 24px; }}
  h1 {{ margin: 0; font-size: 22px; letter-spacing: 0.06em; }}
  .grid {{ display: grid; grid-template-columns: repeat(4, 1fr); gap: 12px; margin-bottom: 24px; }}
  .box {{ border: 1px solid #d1d5db; border-radius: 8px; padding: 12px; }}
  .box span {{ display: block; font-size: 11px; text-transform: uppercase; color: #6b7280; }}
  .box strong {{ display: block; font-size: 22px; margin-top: 4px; font-variant-numeric: tabular-nums; }}
  table {{ width: 100%; border-collapse: collapse; margin-top: 10px; margin-bottom: 24px; font-size: 13px; }}
  th, td {{ border-bottom: 1px solid #e5e7eb; padding: 8px; text-align: left; font-variant-numeric: tabular-nums; }}
  button {{ background: #111827; color: #fff; border: none; padding: 8px 14px; border-radius: 6px; cursor: pointer; }}
  @media print {{ button {{ display: none; }} body {{ margin: 0; }} }}
</style>
</head>
<body>
<header>
  <div><h1>RawBeat &mdash; Health Report ({days} Days)</h1><div>{html.escape(prof['display_name'])} &bull; Local-First Biometric Telemetry &bull; Generated {html.escape(utc_now_iso())}</div></div>
  <button onclick="window.print()">Print / Save PDF</button>
</header>
<div class="grid">
  <div class="box"><span>Recovery</span><strong>{rec['score'] if rec['score'] is not None else '--'} ({rec['status']})</strong></div>
  <div class="box"><span>Day Strain</span><strong>{st['score']:.1f} / 21</strong></div>
  <div class="box"><span>Resting / Min HR</span><strong>{hm['rhr'] if hm['rhr'] is not None else '--'} bpm</strong></div>
  <div class="box"><span>CRC Integrity</span><strong>{hm['crc_pct'] if hm['crc_pct'] is not None else '--'}%</strong></div>
</div>
<h2>Daily Metrics ({days}D Window)</h2>
<table><thead><tr><th>Date</th><th>Avg HR</th><th>Min HR</th><th>Max HR</th><th>HRV rMSSD</th><th>Strain</th><th>Samples</th></tr></thead><tbody>{rows_html}</tbody></table>
<h2>Recent Recorded Sessions</h2>
<table><thead><tr><th>ID</th><th>Started (UTC)</th><th>Samples</th><th>Min / Avg / Max HR</th><th>Battery</th></tr></thead><tbody>{sess_html}</tbody></table>
<p style="font-size:11px;color:#6b7280;">Generated locally by RawBeat (Built by Rahull Yadav · Naivo). Read-only SQLite telemetry.</p>
</body></html>"""


class PulseHandler(SimpleHTTPRequestHandler):
    def __init__(self, *args: Any, **kwargs: Any) -> None:
        super().__init__(*args, directory=str(PUBLIC_DIR), **kwargs)

    def log_message(self, format: str, *args: Any) -> None:
        sys.stdout.write(f"[HTTP] {self.address_string()} - {format % args}\n")
        sys.stdout.flush()

    def send_json(self, payload: Any, status: HTTPStatus = HTTPStatus.OK) -> None:
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def send_text(self, text: str, content_type: str, headers: dict[str, str] | None = None) -> None:
        body = text.encode("utf-8")
        self.send_response(HTTPStatus.OK)
        self.send_header("Content-Type", content_type)
        self.send_header("Cache-Control", "no-store")
        if headers:
            for k, v in headers.items():
                self.send_header(k, v)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def read_raw_body(self, max_bytes: int = 2_000_000) -> bytes:
        length = int(self.headers.get("Content-Length", "0"))
        if length <= 0 or length > max_bytes:
            raise ValueError("Invalid request body length")
        return self.rfile.read(length)

    def read_json_body(self) -> dict[str, Any]:
        data = json.loads(self.read_raw_body(65536).decode("utf-8"))
        if not isinstance(data, dict):
            raise ValueError("JSON body must be an object")
        return data

    def do_POST(self) -> None:
        path = urlparse(self.path).path
        try:
            if path == "/api/profile":
                self.send_json(save_profile(self.read_json_body()))
                return
            if path == "/api/journal" or path == "/api/v12/journal":
                self.send_json(save_journal(self.read_json_body()))
                return
            if path == "/api/breathe":
                self.send_json(save_breathe_session(self.read_json_body()))
                return
            if path == "/api/v12/import-android-sqlite":
                raw = self.read_raw_body(50_000_000)
                self.send_json(import_android_sqlite_bytes(raw))
                return
            if path == "/api/import/csv":
                ctype = (self.headers.get("Content-Type") or "").lower()
                raw = self.read_raw_body(2_000_000).decode("utf-8", errors="replace")
                if "application/json" in ctype:
                    raw = json.loads(raw).get("csv", "")
                self.send_json(import_csv_metrics(raw))
                return
            self.send_json({"error": "Not found"}, HTTPStatus.NOT_FOUND)
        except ValueError as exc:
            self.send_json({"error": str(exc)}, HTTPStatus.BAD_REQUEST)
        except sqlite3.Error as exc:
            self.send_json({"error": f"SQLite write error: {exc}"}, HTTPStatus.INTERNAL_SERVER_ERROR)

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path
        qs = parse_qs(parsed.query)

        if path.startswith("/api/"):
            try:
                if path == "/api/today":
                    self.send_json(fetch_today())
                    return
                if path == "/api/trends":
                    self.send_json(fetch_trends(int(qs.get("days", ["7"])[0])))
                    return
                if path == "/api/profile":
                    self.send_json(fetch_profile())
                    return
                if path == "/api/journal":
                    self.send_json(fetch_journal(qs.get("date", [None])[0]))
                    return
                if path == "/api/insights":
                    self.send_json(fetch_insights())
                    return
                if path == "/api/breathe":
                    self.send_json(fetch_breathe_sessions())
                    return
                if path == "/api/history-probe":
                    self.send_json(fetch_history_probe())
                    return
                if path == "/api/export/csv":
                    days = int(qs.get("days", ["30"])[0])
                    csv_data = build_export_csv(days)
                    self.send_text(
                        csv_data,
                        "text/csv; charset=utf-8",
                        {"Content-Disposition": f'attachment; filename="naivo_pulse_{days}d.csv"'},
                    )
                    return
                if path == "/api/report":
                    days = int(qs.get("days", ["7"])[0])
                    self.send_text(build_printable_report_html(days), "text/html; charset=utf-8")
                    return
                if path == "/api/overview":
                    self.send_json(fetch_overview())
                    return
                if path == "/api/v12/overview":
                    preview = qs.get("preview_sleep", ["0"])[0] in ("1", "true", "yes")
                    self.send_json(fetch_v12_overview(preview_sleep=preview))
                    return
                if path == "/api/v12/export-csv":
                    self.send_text(
                        do_export_v12_csv(),
                        "text/csv; charset=utf-8",
                        {"Content-Disposition": 'attachment; filename="rawbeat_v12_metrics.csv"'},
                    )
                    return
                if path == "/api/v12/export-sqlite":
                    if not APP_DB_PATH.exists():
                        with open_app_db():
                            pass
                    data = APP_DB_PATH.read_bytes()
                    self.send_response(HTTPStatus.OK)
                    self.send_header("Content-Type", "application/x-sqlite3")
                    self.send_header("Content-Disposition", 'attachment; filename="rawbeat_pulse_app.sqlite"')
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                    return
                if path == "/api/live":
                    since_raw = qs.get("since_id", [None])[0]
                    since_id = int(since_raw) if since_raw not in (None, "") else None
                    limit = int(qs.get("limit", ["300"])[0])
                    self.send_json(fetch_live(since_id=since_id, limit=limit))
                    return
                if path == "/api/sessions":
                    self.send_json(fetch_sessions())
                    return
                if path.startswith("/api/sessions/"):
                    sid = int(path[len("/api/sessions/") :].strip("/"))
                    detail = fetch_session_detail(sid)
                    self.send_json(detail if detail else {"error": "Session not found"}, HTTPStatus.OK if detail else HTTPStatus.NOT_FOUND)
                    return
                if path == "/api/raw":
                    limit = int(qs.get("limit", ["120"])[0])
                    self.send_json(fetch_raw_packets(limit=limit, type_filter=qs.get("type", [None])[0]))
                    return
                self.send_json({"error": "Not found"}, HTTPStatus.NOT_FOUND)
                return
            except FileNotFoundError as exc:
                self.send_json({"error": str(exc)}, HTTPStatus.SERVICE_UNAVAILABLE)
                return
            except ValueError:
                self.send_json({"error": "Invalid query parameter"}, HTTPStatus.BAD_REQUEST)
                return
            except sqlite3.Error as exc:
                self.send_json({"error": f"SQLite read error: {exc}"}, HTTPStatus.INTERNAL_SERVER_ERROR)
                return

        if path == "/":
            self.path = "/index.html"
        elif not mimetypes.guess_type(path)[0] and not (PUBLIC_DIR / path.lstrip("/")).exists():
            self.path = "/index.html"

        super().do_GET()


def main() -> None:
    global PORT, DEMO_MODE, DATA_DIR, DB_PATH, APP_DB_PATH

    args = sys.argv[1:]
    db_override = os.environ.get("RAWBEAT_DB_PATH")
    if "--db" in args:
        idx = args.index("--db")
        if idx + 1 < len(args):
            db_override = args[idx + 1]
    if db_override:
        DB_PATH = Path(db_override).expanduser().resolve()
        DATA_DIR = DB_PATH.parent
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        APP_DB_PATH = DATA_DIR / "naivo_pulse_app.sqlite"

    if "--demo" in args:
        DEMO_MODE = True
        DB_PATH = DATA_DIR / "demo_rawbeat.sqlite"
        APP_DB_PATH = DATA_DIR / "demo_rawbeat_app.sqlite"
        demo_seed.seed_demo_databases(DB_PATH, APP_DB_PATH)

    if "--port" in args:
        idx = args.index("--port")
        if idx + 1 < len(args):
            PORT = int(args[idx + 1])

    if not PUBLIC_DIR.exists():
        print(f"Error: public directory missing at {PUBLIC_DIR}", file=sys.stderr)
        sys.exit(1)

    with open_app_db():
        pass

    server = ThreadingHTTPServer((HOST, PORT), PulseHandler)
    mode_label = "DEMO MODE (synthetic)" if DEMO_MODE else "LIVE READ-ONLY"
    print("========================================")
    print(f"RawBeat - Local Biometric Command Center [{mode_label}]")
    print(f"URL:          http://{HOST}:{PORT}")
    print(f"Telemetry DB: {DB_PATH} (read-only WAL)")
    print(f"App DB:       {APP_DB_PATH}")
    print("========================================")
    sys.stdout.flush()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nShutting down dashboard server...")
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
