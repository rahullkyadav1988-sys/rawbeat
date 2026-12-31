"""
NAIVO PULSE - Deterministic Biometric Analytics Engine (Pure Python Stdlib)

Formulas documented transparently:
- HRmax (Tanaka default, user-overridable): 208 - 0.7 * age
- HR Zones 1-5 (Karvonen %HRR when RHR is known, else %HRmax):
    Z1 Restorative: 50-60% | Z2 Aerobic: 60-70% | Z3 Tempo: 70-80%
    Z4 Threshold: 80-90% | Z5 Peak: 90-100%
- Day Strain (0.0-21.0, Banister TRIMP-inspired logarithmic curve):
    weighted_load = sum((delta_min) * zone_weight(hrr))
    strain = 21.0 * (1.0 - exp(-weighted_load / 45.0))
- HRV (Task Force standard):
    rMSSD = sqrt(mean(diff(RR_i)^2)) over contiguous valid intervals (300-2000 ms)
    SDNN  = sample std dev of valid RR intervals in rolling 60s window
- Recovery (0-100%):
    Computed from today's HRV rMSSD & RHR vs rolling 7-to-30d baseline when >= 3 days exist.
- Behavior Insights (Journal Correlations):
    Requires >= 5 "yes" and >= 5 "no" logs paired with Recovery/HRV.
"""

from __future__ import annotations

import math
import sqlite3
from datetime import datetime, timezone
from typing import Any


def parse_iso_utc(ts: str | None) -> datetime | None:
    if not ts:
        return None
    normalized = ts.replace("Z", "+00:00")
    try:
        dt = datetime.fromisoformat(normalized)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        return dt.astimezone(timezone.utc)
    except ValueError:
        return None


def tanaka_max_hr(age: int) -> int:
    return int(round(208.0 - 0.7 * float(age)))


def compute_hrv_from_rows(rr_rows: list[sqlite3.Row]) -> dict[str, Any]:
    if not rr_rows:
        return {
            "rmssd_ms": None,
            "sdnn_ms": None,
            "mean_hr_bpm": None,
            "valid_rr_count": 0,
            "consecutive_pairs": 0,
        }

    entries: list[tuple[int, float]] = []
    segment_id = 0
    prev_ts: int | None = None

    for row in rr_rows:
        ts = int(row["device_timestamp_utc"])
        valid = int(row["is_valid_for_hrv"]) == 1
        rr_ms = float(row["rr_ms"])
        if prev_ts is not None and abs(ts - prev_ts) > 5:
            segment_id += 1
        prev_ts = ts
        if valid and 300.0 <= rr_ms <= 2000.0:
            entries.append((segment_id, rr_ms))
        else:
            segment_id += 1

    if len(entries) < 5:
        return {
            "rmssd_ms": None,
            "sdnn_ms": None,
            "mean_hr_bpm": None,
            "valid_rr_count": len(entries),
            "consecutive_pairs": 0,
        }

    max_run = 1
    run = 1
    for i in range(1, len(entries)):
        if entries[i][0] == entries[i - 1][0]:
            run += 1
            if run > max_run:
                max_run = run
        else:
            run = 1

    if max_run < 5:
        return {
            "rmssd_ms": None,
            "sdnn_ms": None,
            "mean_hr_bpm": None,
            "valid_rr_count": len(entries),
            "consecutive_pairs": 0,
        }

    sq_diffs: list[float] = []
    for i in range(1, len(entries)):
        if entries[i][0] == entries[i - 1][0]:
            diff = entries[i][1] - entries[i - 1][1]
            sq_diffs.append(diff * diff)

    if len(sq_diffs) < 4:
        return {
            "rmssd_ms": None,
            "sdnn_ms": None,
            "mean_hr_bpm": None,
            "valid_rr_count": len(entries),
            "consecutive_pairs": len(sq_diffs),
        }

    rmssd = math.sqrt(sum(sq_diffs) / len(sq_diffs))
    values = [v for _, v in entries]
    mean_rr = sum(values) / len(values)
    variance = sum((v - mean_rr) ** 2 for v in values) / max(len(values) - 1, 1)
    sdnn = math.sqrt(variance)
    mean_hr = (60000.0 / mean_rr) if mean_rr > 0 else None

    return {
        "rmssd_ms": round(rmssd, 1),
        "sdnn_ms": round(sdnn, 1),
        "mean_hr_bpm": round(mean_hr, 1) if mean_hr is not None else None,
        "valid_rr_count": len(values),
        "consecutive_pairs": len(sq_diffs),
    }


def build_karvonen_zone_bounds(max_hr: int, rhr: int | None) -> list[tuple[int, str, int, int, float]]:
    """
    Returns [(zone, label, min_bpm, max_bpm, trimp_weight), ...] using Karvonen %HRR
    when resting HR is known and valid, otherwise %HRmax.
    """
    use_karvonen = rhr is not None and 30 <= rhr < (max_hr - 20)
    if use_karvonen and rhr is not None:
        hrr = max_hr - rhr
        def bpm_at(pct: float) -> int:
            return int(round(rhr + hrr * pct))
    else:
        def bpm_at(pct: float) -> int:
            return int(round(max_hr * pct))

    z1_lo = bpm_at(0.50)
    z2_lo = bpm_at(0.60)
    z3_lo = bpm_at(0.70)
    z4_lo = bpm_at(0.80)
    z5_lo = bpm_at(0.90)

    return [
        (1, "Restorative", 0, max(z2_lo - 1, z1_lo), 0.2),
        (2, "Aerobic", z2_lo, max(z3_lo - 1, z2_lo), 1.0),
        (3, "Tempo", z3_lo, max(z4_lo - 1, z3_lo), 2.2),
        (4, "Threshold", z4_lo, max(z5_lo - 1, z4_lo), 4.2),
        (5, "Peak", z5_lo, max_hr, 6.8),
    ]


def compute_zones_and_strain(
    samples: list[sqlite3.Row],
    max_hr: int,
    rhr: int | None = None,
) -> dict[str, Any]:
    use_karvonen = rhr is not None and 30 <= rhr < (max_hr - 20)
    bounds = build_karvonen_zone_bounds(max_hr, rhr)
    zone_seconds = [0.0] * 5
    total_seconds = 0.0
    weighted_load = 0.0
    active_seconds = 0.0

    prev_dt: datetime | None = None
    for s in samples:
        bpm = float(s["bpm"])
        dt = parse_iso_utc(s["received_at_utc"])
        delta = 1.0
        if prev_dt is not None and dt is not None:
            gap = (dt - prev_dt).total_seconds()
            delta = min(max(gap, 0.5), 5.0)
        prev_dt = dt
        total_seconds += delta

        if use_karvonen and rhr is not None:
            frac = (bpm - float(rhr)) / float(max(max_hr - rhr, 1))
        else:
            frac = bpm / float(max(max_hr, 1))

        if frac < 0.60:
            z_idx = 0
        elif frac < 0.70:
            z_idx = 1
        elif frac < 0.80:
            z_idx = 2
        elif frac < 0.90:
            z_idx = 3
        else:
            z_idx = 4

        zone_seconds[z_idx] += delta
        weighted_load += (delta / 60.0) * bounds[z_idx][4]
        if z_idx >= 1:
            active_seconds += delta

    strain_score = round(21.0 * (1.0 - math.exp(-weighted_load / 45.0)), 1) if samples else 0.0
    bpms = [int(s["bpm"]) for s in samples]
    avg_hr = round(sum(bpms) / len(bpms), 1) if bpms else None
    max_obs = max(bpms) if bpms else None
    z45_minutes = round((zone_seconds[3] + zone_seconds[4]) / 60.0, 1)

    est_calories = (
        round((total_seconds / 60.0) * (1.2 + max(0.0, (avg_hr - 55.0) * 0.08)))
        if (avg_hr and total_seconds > 0)
        else 0
    )

    zones = []
    for idx, (z_num, label, lo, hi, _) in enumerate(bounds):
        sec = round(zone_seconds[idx], 1)
        pct_total = round((zone_seconds[idx] / total_seconds) * 100.0, 1) if total_seconds > 0 else 0.0
        zones.append(
            {
                "zone": z_num,
                "label": label,
                "min_bpm": lo,
                "max_bpm": hi,
                "seconds": sec,
                "pct": pct_total,
            }
        )

    return {
        "score": strain_score,
        "method": "karvonen_hrr" if use_karvonen else "pct_max_hr",
        "active_minutes": round(active_seconds / 60.0, 1),
        "zone45_minutes": z45_minutes,
        "total_minutes": round(total_seconds / 60.0, 1),
        "avg_hr": avg_hr,
        "max_hr": max_obs,
        "est_calories": est_calories,
        "zones": zones,
    }


def detect_overnight_sleep(
    samples: list[sqlite3.Row],
    sleep_need_hours: float,
    imported_sleep: dict[str, Any] | None = None,
) -> dict[str, Any]:
    need_minutes = round(sleep_need_hours * 60)

    if imported_sleep and imported_sleep.get("sleep_minutes") is not None:
        dur_min = round(float(imported_sleep["sleep_minutes"]))
        score = imported_sleep.get("sleep_performance")
        if score is None:
            score = min(100, max(0, round((dur_min / max(need_minutes, 1)) * 100)))
        return {
            "score": round(float(score)),
            "total_minutes": dur_min,
            "efficiency": None,
            "need_minutes": need_minutes,
            "debt_minutes": max(0, need_minutes - dur_min),
            "stages": None,
            "consistency": None,
            "status": "imported_csv",
            "reason": "Imported from CSV baseline (sleep stage breakdown not included in daily summary).",
        }

    if len(samples) < 3600:
        return {
            "score": None,
            "total_minutes": None,
            "efficiency": None,
            "need_minutes": need_minutes,
            "debt_minutes": None,
            "stages": None,
            "consistency": None,
            "status": "no_overnight_data",
            "reason": "Requires at least 3 continuous hours (180 min) of overnight HR recording.",
        }

    best_span: tuple[datetime, datetime, list[int]] | None = None
    span_start: datetime | None = None
    span_prev: datetime | None = None
    span_bpms: list[int] = []

    for s in samples:
        dt = parse_iso_utc(s["received_at_utc"])
        if dt is None:
            continue
        if span_start is None:
            span_start = dt
            span_prev = dt
            span_bpms = [int(s["bpm"])]
        elif span_prev is not None and (dt - span_prev).total_seconds() <= 120:
            span_prev = dt
            span_bpms.append(int(s["bpm"]))
        else:
            if span_prev and (span_prev - span_start).total_seconds() >= 10800:
                if best_span is None or (span_prev - span_start) > (best_span[1] - best_span[0]):
                    best_span = (span_start, span_prev, span_bpms)
            span_start = dt
            span_prev = dt
            span_bpms = [int(s["bpm"])]

    if span_start and span_prev and (span_prev - span_start).total_seconds() >= 10800:
        if best_span is None or (span_prev - span_start) > (best_span[1] - best_span[0]):
            best_span = (span_start, span_prev, span_bpms)

    if best_span is None:
        return {
            "score": None,
            "total_minutes": None,
            "efficiency": None,
            "need_minutes": need_minutes,
            "debt_minutes": None,
            "stages": None,
            "consistency": None,
            "status": "no_overnight_data",
            "reason": "No continuous >=3h overnight window detected yet.",
        }

    dur_min = round((best_span[1] - best_span[0]).total_seconds() / 60.0)
    score = min(100, max(0, round((dur_min / max(need_minutes, 1)) * 100)))
    return {
        "score": score,
        "total_minutes": dur_min,
        "efficiency": None,
        "need_minutes": need_minutes,
        "debt_minutes": max(0, need_minutes - dur_min),
        "stages": None,
        "consistency": None,
        "status": "detected_duration_only",
        "reason": "Detected continuous >=3h overnight window; stages require accelerometer + overnight HRV.",
    }


def compute_recovery(
    hrv_rmssd: float | None,
    rhr: int | None,
    baseline_hrvs: list[float],
    baseline_rhrs: list[float],
    baseline_days_ready: int,
    baseline_days_required: int = 7,
) -> dict[str, Any]:
    hrv_baseline = round(sum(baseline_hrvs) / len(baseline_hrvs), 1) if baseline_hrvs else None
    rhr_baseline = round(sum(baseline_rhrs) / len(baseline_rhrs), 1) if baseline_rhrs else None

    if baseline_days_ready < 3 or hrv_rmssd is None or rhr is None or hrv_baseline is None or rhr_baseline is None:
        return {
            "score": None,
            "status": "calibrating",
            "hrv_rmssd": hrv_rmssd,
            "hrv_baseline": hrv_baseline,
            "rhr": rhr,
            "rhr_baseline": rhr_baseline,
            "baseline_days_ready": baseline_days_ready,
            "baseline_days_required": baseline_days_required,
        }

    hrv_ratio = (hrv_rmssd / max(hrv_baseline, 1.0)) - 1.0
    rhr_delta = rhr_baseline - float(rhr)
    raw_score = 65.0 + max(-35.0, min(30.0, hrv_ratio * 90.0)) + max(-15.0, min(15.0, rhr_delta * 2.5))
    score = max(1, min(100, round(raw_score)))
    if score >= 67:
        status = "high"
    elif score >= 34:
        status = "moderate"
    else:
        status = "low"

    return {
        "score": score,
        "status": status,
        "hrv_rmssd": hrv_rmssd,
        "hrv_baseline": hrv_baseline,
        "rhr": rhr,
        "rhr_baseline": rhr_baseline,
        "baseline_days_ready": baseline_days_ready,
        "baseline_days_required": baseline_days_required,
    }


def compute_anomaly_flag(
    value: float | None,
    baseline: float | None,
    higher_is_worse: bool,
    threshold_pct: float = 0.12,
) -> str:
    if value is None or baseline is None or baseline <= 0:
        return "calibrating"
    diff_ratio = (value - baseline) / baseline
    if higher_is_worse:
        return "elevated" if diff_ratio >= threshold_pct else "in_range"
    return "elevated" if diff_ratio <= -threshold_pct else "in_range"


def compute_habit_correlations(
    journal_rows: list[dict[str, Any]],
    daily_metrics_by_date: dict[str, dict[str, Any]],
    allowed_tags: list[str],
    min_count: int = 5,
) -> list[dict[str, Any]]:
    results = []
    # Pair journal entry on day D with recovery/HRV on day D (or next day D+1 when available)
    paired_entries: list[tuple[set[str], float | None, float | None]] = []
    for entry in journal_rows:
        d = entry["date"]
        dt = None
        try:
            dt = datetime.strptime(d, "%Y-%m-%d").date()
        except ValueError:
            continue
        next_d = dt.fromordinal(dt.toordinal() + 1).isoformat()
        target = daily_metrics_by_date.get(next_d) or daily_metrics_by_date.get(d)
        if not target:
            continue
        paired_entries.append((set(entry["tags"]), target.get("recovery_pct"), target.get("hrv_rmssd")))

    for tag in allowed_tags:
        yes_rec = [r for tags, r, _ in paired_entries if tag in tags and r is not None]
        no_rec = [r for tags, r, _ in paired_entries if tag not in tags and r is not None]
        yes_hrv = [h for tags, _, h in paired_entries if tag in tags and h is not None]
        no_hrv = [h for tags, _, h in paired_entries if tag not in tags and h is not None]

        yes_count = max(len(yes_rec), len(yes_hrv))
        no_count = max(len(no_rec), len(no_hrv))
        ready = yes_count >= min_count and no_count >= min_count

        rec_delta = (
            round((sum(yes_rec) / len(yes_rec)) - (sum(no_rec) / len(no_rec)), 1)
            if (len(yes_rec) >= min_count and len(no_rec) >= min_count)
            else None
        )
        hrv_delta = (
            round((sum(yes_hrv) / len(yes_hrv)) - (sum(no_hrv) / len(no_hrv)), 1)
            if (len(yes_hrv) >= min_count and len(no_hrv) >= min_count)
            else None
        )

        results.append(
            {
                "habit": tag,
                "yes_count": yes_count,
                "no_count": no_count,
                "needed": min_count,
                "ready": ready,
                "recovery_delta_pct": rec_delta,
                "hrv_delta_ms": hrv_delta,
            }
        )

    results.sort(key=lambda x: (not x["ready"], -(abs(x["recovery_delta_pct"] or 0.0))))
    return results
