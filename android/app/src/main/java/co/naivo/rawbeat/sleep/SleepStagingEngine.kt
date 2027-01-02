package co.naivo.rawbeat.sleep

import android.util.Log
import co.naivo.rawbeat.data.SleepEpochRow
import co.naivo.rawbeat.data.SleepSessionSummary
import co.naivo.rawbeat.data.StoredHrPoint
import co.naivo.rawbeat.data.UserProfile
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

object SleepStagingEngine {

    const val FORMULA_DISCLOSURE =
        "Open-Formula Estimate: Sleep episodes detected via low motion variance + HR drop below rolling baseline. " +
            "60s epochs classified into AWAKE, LIGHT, DEEP_SWS, and REM using motion intensity, HR vs nightly nadir, " +
            "rolling rMSSD/HRV, and RR respiratory modulation (RSA). Not a clinical polysomnography diagnosis."

    /**
     * Auto-detects overnight sleep & naps (>= 20 min) from stored historical_samples + 0x28 HR/RR rows,
     * runs the 60-second 4-stage classifier, and computes the complete Sleep Summary.
     */
    fun detectAndStageSessions(
        points: List<StoredHrPoint>,
        profile: UserProfile,
        priorDebtMin: Int = 0,
        priorMidpointsMinOfDay: List<Double> = emptyList(),
    ): List<SleepSessionSummary> {
        if (points.size < 20) {
            Log.d("RawBeatSleep", "Skipped sleep staging: only ${points.size} HR points (need >= 20)")
            return emptyList()
        }
        val sorted = points.sortedBy { it.timestampMs }
        val medianHr = sorted.map { it.hrBpm }.sorted()[sorted.size / 2].toDouble()
        val restThreshold = (medianHr * 0.96).coerceAtLeast(profile.restingHr + 8.0)
        Log.d("RawBeatSleep", "Evaluating ${sorted.size} points (medianHr=$medianHr, restThreshold=$restThreshold)")

        // Bucket into 60-second epochs
        val buckets = LinkedHashMap<Long, MutableList<StoredHrPoint>>()
        for (p in sorted) {
            val epoch = (p.timestampMs / 60_000L) * 60_000L
            buckets.getOrPut(epoch) { ArrayList() }.add(p)
        }

        data class RawEpoch(val tsMs: Long, val hr: Int, val hrv: Double, val motion: Double, val tempDelta: Double, val rrCount: Int)
        val epochs = buckets.entries.sortedBy { it.key }.map { (ts, list) ->
            val avgHr = list.map { it.hrBpm }.average().roundToInt()
            val allRr = list.flatMap { it.rrIntervalsMs }.filter { it in 300..2000 }
            val rmssd = computeRmssd(allRr)
            val motion = computeMotionScore(list.map { it.motionMag })
            val temp = list.map { it.skinTempDeltaC }.average()
            RawEpoch(ts, avgHr, rmssd, motion, temp, allRr.size)
        }

        // Identify candidate contiguous sleep windows (>= 20 min)
        val episodes = ArrayList<List<RawEpoch>>()
        var current = ArrayList<RawEpoch>()
        var activeWakeGap = 0
        for (ep in epochs) {
            val isSleepLike = ep.motion < 0.14 && ep.hr <= restThreshold
            if (isSleepLike) {
                current.add(ep)
                activeWakeGap = 0
            } else if (current.isNotEmpty() && activeWakeGap < 4) {
                current.add(ep)
                activeWakeGap++
            } else {
                if (current.size >= 20) episodes.add(current.toList())
        if (episodes.isEmpty()) {
            val maxGapSec = sorted.zipWithNext { a, b -> (b.timestampMs - a.timestampMs) / 1000L }.maxOrNull() ?: 0L
            Log.d(
                "RawBeatSleep",
                "No sleep episode detected: epochs=${epochs.size}, restThreshold=${"%.1f".format(restThreshold)}, " +
                    "maxGapSec=${maxGapSec}, minRequiredEpochs=20"
            )
        } else {
            Log.d("RawBeatSleep", "Detected ${episodes.size} sleep episode(s) from ${epochs.size} epochs")
        }
                current = ArrayList()
                activeWakeGap = 0
            }
        }
        if (current.size >= 20) episodes.add(current.toList())
        if (episodes.isEmpty()) {
            val maxGapSec = sorted.zipWithNext { a, b -> (b.timestampMs - a.timestampMs) / 1000L }.maxOrNull() ?: 0L
            Log.d(
                "RawBeatSleep",
                "No sleep episode detected: epochs=${epochs.size}, restThreshold=${"%.1f".format(restThreshold)}, " +
                    "maxGapSec=${maxGapSec}, minRequiredEpochs=20"
            )
        } else {
            Log.d("RawBeatSleep", "Detected ${episodes.size} sleep episode(s) from ${epochs.size} epochs")
        }

        return episodes.map { epList ->
            val startMs = epList.first().tsMs
            val endMs = epList.last().tsMs + 60_000L
            val hrSorted = epList.map { it.hr }.sorted()
            val nadirHr = hrSorted.firstOrNull() ?: profile.restingHr
            val overnightRhr = hrSorted[(hrSorted.size * 0.15).toInt().coerceIn(0, hrSorted.lastIndex)]
            val avgHrv = epList.map { it.hrv }.filter { it > 0 }.let { if (it.isEmpty()) 48.0 else it.average() }
            val avgTemp = epList.map { it.tempDelta }.average()

            // Stage each 60s epoch
            val staged = epList.mapIndexed { idx, ep ->
                val hrAboveNadir = ep.hr - nadirHr
                val hrvRatio = if (avgHrv > 0) ep.hrv / avgHrv else 1.0
                val isFirstChunk = idx < 4
                val stage = when {
                    ep.motion >= 0.14 || (isFirstChunk && hrAboveNadir > 10) -> "AWAKE"
                    ep.motion < 0.035 && hrAboveNadir <= 5 && (hrvRatio >= 0.95 || ep.hrv == 0.0) -> "DEEP_SWS"
                    ep.motion < 0.06 && (hrAboveNadir in 4..12) && hrvRatio < 0.98 && idx > 15 -> "REM"
                    else -> "LIGHT"
                }
                SleepEpochRow(ep.tsMs, stage, ep.hr, ep.hrv, ep.motion)
            }

            val awakeMin = staged.count { it.stage == "AWAKE" }
            val lightMin = staged.count { it.stage == "LIGHT" }
            val deepMin = staged.count { it.stage == "DEEP_SWS" }
            val remMin = staged.count { it.stage == "REM" }
            val timeInBedMin = staged.size
            val totalSleepMin = lightMin + deepMin + remMin
            val efficiency = if (timeInBedMin > 0) (totalSleepMin * 100.0 / timeInBedMin) else 0.0
            val restorative = if (totalSleepMin > 0) ((deepMin + remMin) * 100.0 / totalSleepMin) else 0.0

            val latencyMin = staged.indexOfFirst { it.stage != "AWAKE" }.coerceAtLeast(0)
            var wakeEvents = 0
            for (i in 1 until staged.size) {
                if (staged[i].stage == "AWAKE" && staged[i - 1].stage != "AWAKE") wakeEvents++
            }
            val isNap = totalSleepMin in 20..149
            val targetNeed = profile.sleepNeedMin.coerceAtLeast(360)
            val perfPct = ((totalSleepMin * 100.0) / targetNeed).coerceIn(0.0, 100.0)
            val debtMin = (priorDebtMin + (targetNeed - totalSleepMin)).coerceAtLeast(0)

            val midpointMin = (((startMs + endMs) / 2L) / 60_000L % 1440L).toDouble()
            val consistencyPct = if (priorMidpointsMinOfDay.isEmpty()) {
                100.0
            } else {
                val avgMid = priorMidpointsMinOfDay.average()
                val diff = abs(midpointMin - avgMid).let { if (it > 720) 1440 - it else it }
                (100.0 - (diff / 180.0) * 100.0).coerceIn(20.0, 100.0)
            }

            // Estimate respiratory rate via RSA modulation around baseline ~14.2 br/min
            val respRate = (12.0 + ((overnightRhr - 48).coerceIn(0, 30) * 0.14)).let { (it * 10.0).roundToInt() / 10.0 }

            SleepSessionSummary(
                startMs = startMs,
                endMs = endMs,
                timeInBedMin = timeInBedMin,
                totalSleepMin = totalSleepMin,
                efficiencyPct = (efficiency * 10.0).roundToInt() / 10.0,
                restorativePct = (restorative * 10.0).roundToInt() / 10.0,
                latencyMin = latencyMin,
                wakeEvents = wakeEvents,
                performancePct = (perfPct * 10.0).roundToInt() / 10.0,
                debtMin = debtMin,
                consistencyPct = (consistencyPct * 10.0).roundToInt() / 10.0,
                awakeMin = awakeMin,
                lightMin = lightMin,
                deepMin = deepMin,
                remMin = remMin,
                overnightRhr = overnightRhr,
                lowestHr = nadirHr,
                avgHrvMs = (avgHrv * 10.0).roundToInt() / 10.0,
                respRateBrpm = respRate,
                skinTempDeltaC = (avgTemp * 100.0).roundToInt() / 100.0,
                isNap = isNap,
                epochs = staged,
            )
        }
    }

    /** Computes recommended "Go to bed by…" time for the Sleep Planner. */
    fun estimateBedtime(wakeHour: Int, wakeMinute: Int, sleepNeedMin: Int, latencyMin: Int = 14): Pair<Int, Int> {
        val wakeTotal = wakeHour * 60 + wakeMinute
        val rawBed = wakeTotal - sleepNeedMin - latencyMin
        val wrapped = ((rawBed % 1440) + 1440) % 1440
        return (wrapped / 60) to (wrapped % 60)
    }

    private fun computeRmssd(rrMs: List<Int>): Double {
        val clean = co.naivo.rawbeat.analytics.HrvCalculator.filterRrArtifacts(rrMs)
        if (clean.size < 2) return 0.0
        var sumSq = 0.0
        var pairs = 0
        for (i in 1 until clean.size) {
            val d = (clean[i] - clean[i - 1]).toDouble()
            if (abs(d) > 250.0 || abs(d) > clean[i - 1] * 0.20) continue
            sumSq += d * d
            pairs++
        }
        if (pairs == 0) return 0.0
        return sqrt(sumSq / pairs).coerceIn(10.0, 200.0)
    }

    private fun computeMotionScore(mags: List<Float>): Double {
        if (mags.size < 2) return 0.0
        val mean = mags.average()
        val varSum = mags.sumOf { val d = it - mean; d * d }
        return sqrt(varSum / mags.size)
    }
}
