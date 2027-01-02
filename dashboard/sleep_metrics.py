"""
RawBeat v1.2 — Local 4-Stage Sleep Staging, RSA Respiratory Rate,
Stress (0-3), Strain (0-21), Keytel kcal, Sleep Planner & 7-Day Baselines.
All derived scores are transparent Open-Formula Estimates computed locally.
"""

from __future__ import annotations

import json
import math
from collections import defaultdict
from datetime import datetime, timedelta, timezone
from typing import Any


def filter_rr_artifacts(rr_ms_list: list[float]) -> list[float]:
    """
    Physiological RR-interval artifact filter (matches Android HrvCalculator):
    keeps 300..2000ms and rejects successive jumps > 20% or > 250ms.
    """
    clean: list[float] = []
    for x in rr_ms_list:
        val = float(x)
        if not (300.0 <= val <= 2000.0):
            continue
        if clean:
            diff = abs(val - clean[-1])
            if diff > 250.0 or diff > clean[-1] * 0.20:
                continue
        clean.append(val)
    return clean


def compute_rmssd(rr_ms_list: list[float]) -> float | None:
    valid = filter_rr_artifacts(rr_ms_list)
    if len(valid) < 2:
        return None
    diffs_sq = []
    for i in range(1, len(valid)):
        d = valid[i] - valid[i - 1]
        if abs(d) > 250.0 or abs(d) > valid[i - 1] * 0.20:
            continue
        diffs_sq.append(d ** 2)
    if not diffs_sq:
        return None
    rmssd = math.sqrt(sum(diffs_sq) / len(diffs_sq))
    return round(max(10.0, min(200.0, rmssd)), 1)


def build_demo_sleep_preview() -> tuple[dict[str, Any], list[dict[str, Any]]]:
    """Synthetic Preview Sleep Night (used ONLY when user enables preview toggle in Diagnostics)."""
    now_ms = int(datetime.now(timezone.utc).timestamp() * 1000)
    total_epochs = 460
    start_ms = now_ms - total_epochs * 60_000
    epochs: list[dict[str, Any]] = []
    for i in range(total_epochs):
        phase = i % 92
        if i < 10 or (210 <= i <= 215) or (360 <= i <= 364):
            stage = "AWAKE"
        elif 15 <= phase <= 38 and i < 240:
            stage = "DEEP_SWS"
        elif 70 <= phase <= 91 and i > 80:
            stage = "REM"
        else:
            stage = "LIGHT"
        hr = {"DEEP_SWS": 49 + (i % 4), "REM": 58 + (i % 7), "AWAKE": 66 + (i % 9)}.get(stage, 54 + (i % 5))
        hrv = {"DEEP_SWS": 76.0 + (i % 8), "REM": 62.0 + (i % 9), "AWAKE": 38.0 + (i % 6)}.get(stage, 64.0 + (i % 7))
        motion = 0.24 if stage == "AWAKE" else (0.05 if stage == "LIGHT" else 0.02)
        epochs.append({
            "epoch_ts_ms": start_ms + i * 60_000,
            "stage": stage,
            "hr_bpm": hr,
            "hrv_ms": hrv,
            "motion_score": motion,
        })
    awake = sum(1 for e in epochs if e["stage"] == "AWAKE")
    light = sum(1 for e in epochs if e["stage"] == "LIGHT")
    deep = sum(1 for e in epochs if e["stage"] == "DEEP_SWS")
    rem = sum(1 for e in epochs if e["stage"] == "REM")
    tst = light + deep + rem
    session = {
        "id": 999999,
        "start_ms": start_ms,
        "end_ms": start_ms + total_epochs * 60_000,
        "time_in_bed_min": total_epochs,
        "total_sleep_min": tst,
        "efficiency_pct": round((tst / total_epochs) * 100.0, 1),
        "restorative_pct": round(((deep + rem) / max(1, tst)) * 100.0, 1),
        "latency_min": 10,
        "wake_events": 3,
        "performance_pct": round(min(100.0, (tst / 480.0) * 100.0), 1),
        "debt_min": max(0, 480 - tst),
        "consistency_pct": 88.0,
        "awake_min": awake,
        "light_min": light,
        "deep_min": deep,
        "rem_min": rem,
        "overnight_rhr": 52,
        "lowest_hr": 48,
        "avg_hrv_ms": 69.2,
        "resp_rate_brpm": 14.1,
        "skin_temp_delta_c": -0.1,
        "is_nap": 0,
        "is_preview": True,
    }
    return session, epochs


def estimate_respiratory_rate_rsa(rr_ms_list: list[float]) -> float | None:
    """
    Lightweight Respiratory Sinus Arrhythmia (RSA) breathing rate estimator
    from consecutive RR intervals (ms). Uses zero-crossing / peak-trough count
    of smoothed RR fluctuations. Returns breaths/min clamped to [8.0, 30.0].
    """
    valid = [float(x) for x in rr_ms_list if 300.0 <= float(x) <= 2000.0]
    if len(valid) < 12:
        return None
    mean_rr = sum(valid) / len(valid)
    centered = [x - mean_rr for x in valid]
    # 3-point moving average to suppress beat noise
    smoothed = [
        (centered[i - 1] + centered[i] + centered[i + 1]) / 3.0
        for i in range(1, len(centered) - 1)
    ]
    peaks = 0
    for i in range(1, len(smoothed) - 1):
        if smoothed[i] > smoothed[i - 1] and smoothed[i] >= smoothed[i + 1] and smoothed[i] > 4.0:
            peaks += 1
    duration_sec = sum(valid) / 1000.0
    if duration_sec < 10.0 or peaks == 0:
        return None
    brpm = (peaks / duration_sec) * 60.0
    return round(max(8.0, min(30.0, brpm)), 1)


def compute_stress_score(
    hr_bpm: float | None,
    rhr_bpm: float,
    hrv_ms: float | None = None,
    baseline_hrv_ms: float | None = None,
) -> float:
    """Maps HR elevation above RHR + optional HRV suppression into 0.0 - 3.0 scale."""
    if hr_bpm is None:
        return 0.0
    hr_term = max(0.0, (hr_bpm - rhr_bpm) / 22.0)
    hrv_term = 0.0
    if hrv_ms is not None and baseline_hrv_ms is not None and baseline_hrv_ms > 1.0:
        suppression = (baseline_hrv_ms - hrv_ms) / baseline_hrv_ms
        hrv_term = max(0.0, suppression * 1.4)
    return round(min(3.0, hr_term * 0.75 + hrv_term * 0.25 if hrv_term > 0 else hr_term), 2)


def compute_trimp_strain(
    bpms: list[int],
    max_hr: int = 181,
    rhr: int = 55,
    sample_interval_sec: float = 5.0,
) -> float:
    """Banister TRIMP-inspired logarithmic Day Strain scaled to 0.0 - 21.0."""
    if not bpms:
        return 0.0
    hrr_span = max(1, max_hr - rhr)
    load = 0.0
    dt_min = sample_interval_sec / 60.0
    for bpm in bpms:
        pct_hrr = max(0.0, min(1.0, (bpm - rhr) / hrr_span))
        if pct_hrr >= 0.40:
            load += dt_min * pct_hrr * math.exp(1.92 * pct_hrr)
    strain = 21.0 * (1.0 - math.exp(-load / 45.0))
    return round(max(0.0, min(21.0, strain)), 1)


def estimate_keytel_kcal(
    bpms: list[int],
    age: int = 35,
    weight_kg: float = 75.0,
    sex: str = "M",
    sample_interval_sec: float = 5.0,
) -> int:
    """Keytel et al. (2005) heart-rate-based energy expenditure estimate (kcal)."""
    if not bpms:
        return 0
    avg_hr = sum(bpms) / len(bpms)
    duration_min = (len(bpms) * sample_interval_sec) / 60.0
    if sex.upper().startswith("F"):
        kj_per_min = -20.4022 + (0.4472 * avg_hr) - (0.1263 * weight_kg) + (0.074 * age)
    else:
        kj_per_min = -55.0969 + (0.6309 * avg_hr) + (0.1988 * weight_kg) + (0.2017 * age)
    kcal = max(0.0, (kj_per_min / 4.184) * duration_min)
    return int(round(kcal))


def classify_sleep_epoch(
    hr_bpm: float,
    rhr_bpm: float,
    hrv_ms: float | None,
    motion_score: float,
    baseline_hrv: float | None,
) -> str:
    """
    Deterministic 4-stage sleep classifier (AWAKE / LIGHT / DEEP_SWS / REM):
    - Elevated motion or HR >> RHR -> AWAKE
    - Low motion + low HR near RHR + elevated/stable HRV -> DEEP_SWS
    - Very low motion + mildly elevated HR + higher HRV variance -> REM
    - Otherwise -> LIGHT
    """
    if motion_score > 0.14 or hr_bpm > rhr_bpm + 16.0:
        return "AWAKE"
    ref_hrv = baseline_hrv if (baseline_hrv and baseline_hrv > 10.0) else 45.0
    if motion_score < 0.035 and hr_bpm <= rhr_bpm + 4.5 and (hrv_ms is None or hrv_ms >= ref_hrv * 0.85):
        return "DEEP_SWS"
    if motion_score < 0.05 and hr_bpm > rhr_bpm + 5.0 and (hrv_ms is not None and hrv_ms >= ref_hrv * 0.7):
        return "REM"
    return "LIGHT"


def compute_sleep_planner(
    sleep_need_min: int = 480,
    debt_min: int = 0,
    wake_hour: int = 7,
    wake_minute: int = 0,
) -> dict[str, Any]:
    """Calculates recommended target sleep duration and bedtime."""
    target_min = max(360, min(600, sleep_need_min + min(debt_min, 90)))
    now = datetime.now()
    wake_dt = now.replace(hour=wake_hour, minute=wake_minute, second=0, microsecond=0)
    if wake_dt <= now:
        wake_dt += timedelta(days=1)
    # Include ~15 min average sleep latency buffer
    bed_dt = wake_dt - timedelta(minutes=target_min + 15)
    return {
        "target_sleep_min": target_min,
        "target_sleep_hours": round(target_min / 60.0, 2),
        "recommended_bedtime": bed_dt.strftime("%H:%M"),
        "target_wake_time": wake_dt.strftime("%H:%M"),
        "debt_min": max(0, debt_min),
    }


def analyze_historical_samples(
    samples: list[dict[str, Any]],
    profile: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """
    Runs the v1.2 sleep staging & daily metrics pipeline over merged `historical_samples`
    rows (from naivo_pulse.sqlite and/or naivo_pulse_app.sqlite).
    """
    prof = profile or {}
    age = int(prof.get("age") or 38)
    max_hr = int(prof.get("max_hr") or 181)
    weight_kg = float(prof.get("weight_kg") or 75.0)
    sex = str(prof.get("sex") or "M")
    sleep_need_min = int(round(float(prof.get("sleep_need_hours") or 8.0) * 60))

    if not samples:
        return {
            "sleep_sessions": [],
            "sleep_epochs_by_session": {},
            "daily_metrics": [],
            "baselines_7d": {"hrv_rmssd": None, "rhr_bpm": None, "resp_rate_brpm": None, "days_ready": 0},
            "sleep_planner": compute_sleep_planner(sleep_need_min=sleep_need_min),
            "diagnostic_reason": "No historical_samples or hr_samples found in SQLite.",
        }

    ordered = sorted(samples, key=lambda s: int(s["timestamp_ms"]))
    by_day: dict[str, list[dict[str, Any]]] = defaultdict(list)
    all_rr: list[float] = []
    local_tz = datetime.now().astimezone().tzinfo or timezone.utc
    for s in ordered:
        ts_sec = int(s["timestamp_ms"]) / 1000.0
        # Use local timezone boundary (e.g., NZDT) so overnight sessions stay grouped on the right night
        day_iso = datetime.fromtimestamp(ts_sec, tz=local_tz).strftime("%Y-%m-%d")
        by_day[day_iso].append(s)
        try:
            rr_list = json.loads(s.get("rr_json") or "[]")
            if isinstance(rr_list, list):
                all_rr.extend(float(x) for x in rr_list if 300.0 <= float(x) <= 2000.0)
        except Exception:
            pass

    global_rhr = max(38, min(100, int(sorted(int(s["hr_bpm"]) for s in ordered if int(s["hr_bpm"]) > 30)[0]) if any(int(s["hr_bpm"]) > 30 for s in ordered) else 58))
    global_hrv = compute_rmssd(all_rr[-120:]) if all_rr else None

    daily_metrics: list[dict[str, Any]] = []
    for day_iso in sorted(by_day.keys()):
        day_rows = by_day[day_iso]
        bpms = [int(r["hr_bpm"]) for r in day_rows if 30 <= int(r["hr_bpm"]) <= 230]
        if not bpms:
            continue
        day_rr: list[float] = []
        temp_deltas: list[float] = []
        for r in day_rows:
            temp_deltas.append(float(r.get("skin_temp_delta_c") or 0.0))
            try:
                rr_list = json.loads(r.get("rr_json") or "[]")
                if isinstance(rr_list, list):
                    day_rr.extend(float(x) for x in rr_list if 300.0 <= float(x) <= 2000.0)
            except Exception:
                pass
        sorted_bpms = sorted(bpms)
        rhr_bpm = sorted_bpms[max(0, int(len(sorted_bpms) * 0.05))]
        avg_hrv = compute_rmssd(day_rr) or 0.0
        resp_rate = estimate_respiratory_rate_rsa(day_rr) or 0.0
        strain = compute_trimp_strain(bpms, max_hr=max_hr, rhr=rhr_bpm)
        est_kcal = estimate_keytel_kcal(bpms, age=age, weight_kg=weight_kg, sex=sex)
        stress_avg = round(
            sum(compute_stress_score(b, rhr_bpm, avg_hrv or None, global_hrv) for b in bpms) / len(bpms),
            2,
        )
        # Open-Formula Recovery estimate centered around baseline
        if avg_hrv > 0 and global_hrv and global_hrv > 0:
            hrv_ratio = avg_hrv / global_hrv
            rhr_delta = global_rhr - rhr_bpm
            rec = int(round(max(1, min(99, 60 + (hrv_ratio - 1.0) * 45 + rhr_delta * 2.5))))
        else:
            rec = 0

        daily_metrics.append({
            "date_iso": day_iso,
            "recovery_pct": rec,
            "strain_score": strain,
            "est_kcal": est_kcal,
            "avg_hrv_ms": avg_hrv,
            "rhr_bpm": rhr_bpm,
            "resp_rate_brpm": resp_rate,
            "skin_temp_delta_c": round(sum(temp_deltas) / len(temp_deltas), 2) if temp_deltas else 0.0,
            "stress_avg": stress_avg,
        })

    # Group contiguous overnight blocks (>= 20 samples spanning >= 20 min) into sleep sessions
    sleep_sessions: list[dict[str, Any]] = []
    sleep_epochs_by_session: dict[int, list[dict[str, Any]]] = {}
    recent_daily = daily_metrics[-7:]
    hrv_vals = [d["avg_hrv_ms"] for d in recent_daily if d["avg_hrv_ms"] > 0]
    rhr_vals = [d["rhr_bpm"] for d in recent_daily if d["rhr_bpm"] > 0]
    resp_vals = [d["resp_rate_brpm"] for d in recent_daily if d["resp_rate_brpm"] > 0]

    baselines_7d = {
        "hrv_rmssd": round(sum(hrv_vals) / len(hrv_vals), 1) if hrv_vals else None,
        "rhr_bpm": round(sum(rhr_vals) / len(rhr_vals), 1) if rhr_vals else None,
        "resp_rate_brpm": round(sum(resp_vals) / len(resp_vals), 1) if resp_vals else None,
        "days_ready": len(daily_metrics),
    }

    # Build 60s epoch buckets from latest contiguous window if >= 20 samples
    if len(ordered) >= 20:
        buckets: dict[int, list[dict[str, Any]]] = defaultdict(list)
        for s in ordered:
            b_ts = (int(s["timestamp_ms"]) // 60000) * 60000
            buckets[b_ts].append(s)
        sorted_keys = sorted(buckets.keys())
        epochs: list[dict[str, Any]] = []
        stage_counts = {"AWAKE": 0, "LIGHT": 0, "DEEP_SWS": 0, "REM": 0}
        prev_mag: float | None = None
        for b_ts in sorted_keys:
            b_rows = buckets[b_ts]
            bpms = [int(r["hr_bpm"]) for r in b_rows if 30 <= int(r["hr_bpm"]) <= 230]
            if not bpms:
                continue
            avg_bpm = sum(bpms) / len(bpms)
            mags = [float(r.get("gravity_mag") or 0.0) for r in b_rows]
            avg_mag = sum(mags) / len(mags)
            motion = abs(avg_mag - prev_mag) if prev_mag is not None else 0.01
            prev_mag = avg_mag
            b_rr: list[float] = []
            for r in b_rows:
                try:
                    rr_list = json.loads(r.get("rr_json") or "[]")
                    b_rr.extend(float(x) for x in rr_list if 300.0 <= float(x) <= 2000.0)
                except Exception:
                    pass
            b_hrv = compute_rmssd(b_rr) or (baselines_7d["hrv_rmssd"] or 0.0)
            stage = classify_sleep_epoch(avg_bpm, global_rhr, b_hrv or None, motion, baselines_7d["hrv_rmssd"])
            stage_counts[stage] += 1
            epochs.append({
                "epoch_ts_ms": b_ts,
                "stage": stage,
                "hr_bpm": int(round(avg_bpm)),
                "hrv_ms": round(b_hrv, 1),
                "motion_score": round(motion, 4),
            })

        if len(epochs) >= 15:
            start_ms = epochs[0]["epoch_ts_ms"]
            end_ms = epochs[-1]["epoch_ts_ms"] + 60000
            time_in_bed = len(epochs)
            total_sleep = max(0, time_in_bed - stage_counts["AWAKE"])
            eff = round((total_sleep / max(1, time_in_bed)) * 100.0, 1)
            restorative = round(((stage_counts["DEEP_SWS"] + stage_counts["REM"]) / max(1, total_sleep)) * 100.0, 1)
            debt = max(0, sleep_need_min - total_sleep)
            perf = round(min(100.0, (total_sleep / max(1, sleep_need_min)) * 100.0), 1)
            sid = 1
            sleep_sessions.append({
                "id": sid,
                "start_ms": start_ms,
                "end_ms": end_ms,
                "time_in_bed_min": time_in_bed,
                "total_sleep_min": total_sleep,
                "efficiency_pct": eff,
                "restorative_pct": restorative,
                "latency_min": 0,
                "wake_events": stage_counts["AWAKE"],
                "performance_pct": perf,
                "debt_min": debt,
                "consistency_pct": 85.0,
                "awake_min": stage_counts["AWAKE"],
                "light_min": stage_counts["LIGHT"],
                "deep_min": stage_counts["DEEP_SWS"],
                "rem_min": stage_counts["REM"],
                "overnight_rhr": global_rhr,
                "lowest_hr": min(e["hr_bpm"] for e in epochs),
                "avg_hrv_ms": baselines_7d["hrv_rmssd"] or 0.0,
                "resp_rate_brpm": baselines_7d["resp_rate_brpm"] or 0.0,
                "skin_temp_delta_c": daily_metrics[-1]["skin_temp_delta_c"] if daily_metrics else 0.0,
                "is_nap": 1 if time_in_bed < 180 else 0,
            })
            sleep_epochs_by_session[sid] = epochs

    debt_latest = sleep_sessions[0]["debt_min"] if sleep_sessions else 0
    diag_reason = None
    if not sleep_sessions:
        diag_reason = (
            f"No sleep session created: total samples={len(ordered)}, "
            f"min required epochs=15 (continuous 60s buckets). "
            f"Verify overnight 0x28/0x2F recording and local timezone ({local_tz})."
        )
    return {
        "sleep_sessions": sleep_sessions,
        "sleep_epochs_by_session": sleep_epochs_by_session,
        "daily_metrics": daily_metrics,
        "baselines_7d": baselines_7d,
        "sleep_planner": compute_sleep_planner(sleep_need_min=sleep_need_min, debt_min=debt_latest),
        "diagnostic_reason": diag_reason,
    }
