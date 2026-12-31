package co.naivo.rawbeat.analytics

import co.naivo.rawbeat.ble.FrameCodec
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class HrvMetrics(
    val rmssdMs: Double,
    val sdnnMs: Double,
    val meanHrBpm: Double,
    val validIntervalCount: Int,
    val consecutivePairCount: Int,
)

data class HrZone(
    val zone: Int,
    val label: String,
    val minBpm: Int,
    val maxBpm: Int,
    val seconds: Double,
    val pct: Double,
)

class HrvCalculator(
    private val maxWindowMillis: Long = 60_000L,
    private val maxIntervals: Int = 120,
    private val minConsecutiveIntervals: Int = 5,
) {
    private data class RrEntry(
        val timestampMs: Long,
        val rrMs: Double,
        val segmentId: Long,
    )

    private val entries = ArrayList<RrEntry>()
    private var currentSegmentId: Long = 0
    private var lastSampleTimestampMs: Long? = null

    fun ingest(timestampMs: Long, rrIntervalsMs: List<Int>) {
        lastSampleTimestampMs?.let { prev ->
            if (timestampMs - prev > 5_000L) currentSegmentId++
        }
        lastSampleTimestampMs = timestampMs
        if (rrIntervalsMs.isEmpty()) return

        for (rr in rrIntervalsMs) {
            if (!FrameCodec.isValidRrForHrv(rr)) {
                currentSegmentId++
                continue
            }
            val rrDouble = rr.toDouble()
            val prev = entries.lastOrNull()
            if (prev != null && prev.segmentId == currentSegmentId) {
                val diff = abs(rrDouble - prev.rrMs)
                if (diff > 250.0 || diff > prev.rrMs * 0.20) {
                    // Ectopic / optical motion artifact rejection: skip beat and break pair run
                    currentSegmentId++
                    continue
                }
            }
            entries.add(RrEntry(timestampMs, rrDouble, currentSegmentId))
        }
        prune(timestampMs)
    }

    fun markGap() {
        currentSegmentId++
    }

    fun reset() {
        entries.clear()
        currentSegmentId = 0
        lastSampleTimestampMs = null
    }

    private fun prune(nowMs: Long) {
        val cutoff = nowMs - maxWindowMillis
        entries.removeAll { it.timestampMs < cutoff }
        if (entries.size > maxIntervals) {
            entries.subList(0, entries.size - maxIntervals).clear()
        }
    }

    fun compute(): HrvMetrics? {
        if (entries.size < minConsecutiveIntervals) return null
        var maxRun = 1
        var run = 1
        for (i in 1 until entries.size) {
            if (entries[i].segmentId == entries[i - 1].segmentId) {
                run++
                if (run > maxRun) maxRun = run
            } else {
                run = 1
            }
        }
        if (maxRun < minConsecutiveIntervals) return null

        var sumSqDiff = 0.0
        var pairs = 0
        for (i in 1 until entries.size) {
            if (entries[i].segmentId == entries[i - 1].segmentId) {
                val d = entries[i].rrMs - entries[i - 1].rrMs
                sumSqDiff += d * d
                pairs++
            }
        }
        if (pairs < minConsecutiveIntervals - 1) return null

        val rmssdRaw = sqrt(sumSqDiff / pairs)
        val rmssd = rmssdRaw.coerceIn(10.0, 200.0)
        val meanRr = entries.sumOf { it.rrMs } / entries.size
        val variance = entries.sumOf { (it.rrMs - meanRr) * (it.rrMs - meanRr) } / (entries.size - 1).coerceAtLeast(1)
        val sdnn = sqrt(variance).coerceIn(10.0, 250.0)
        val meanHr = if (meanRr > 0) 60000.0 / meanRr else 0.0
        return HrvMetrics(rmssd, sdnn, meanHr, entries.size, pairs)
    }

    companion object {
        /**
         * Shared physiological RR-interval artifact filter:
         * keeps 300..2000ms and rejects successive jumps > 20% or > 250ms.
         */
        fun filterRrArtifacts(rrMs: List<Int>): List<Int> {
            val clean = ArrayList<Int>(rrMs.size)
            for (rr in rrMs) {
                if (rr !in 300..2000) continue
                val prev = clean.lastOrNull()
                if (prev != null) {
                    val diff = abs(rr - prev)
                    if (diff > 250 || diff > prev * 0.20) continue
                }
                clean.add(rr)
            }
            return clean
        }
        fun computeZonesAndStrain(bpms: List<Int>, maxHr: Int = 185, rhr: Int? = null): Pair<Double, List<HrZone>> {
            val useKarvonen = rhr != null && rhr in 30 until (maxHr - 20)
            fun at(pct: Double): Int =
                if (useKarvonen && rhr != null) (rhr + (maxHr - rhr) * pct).roundToInt()
                else (maxHr * pct).roundToInt()

            val bounds = listOf(
                Triple(1, "Restorative", 0 to (at(0.60) - 1)),
                Triple(2, "Aerobic", at(0.60) to (at(0.70) - 1)),
                Triple(3, "Tempo", at(0.70) to (at(0.80) - 1)),
                Triple(4, "Threshold", at(0.80) to (at(0.90) - 1)),
                Triple(5, "Peak", at(0.90) to maxHr),
            )
            val weights = doubleArrayOf(0.2, 1.0, 2.2, 4.2, 6.8)
            val sec = DoubleArray(5)
            var load = 0.0
            for (bpm in bpms) {
                val frac = if (useKarvonen && rhr != null) {
                    (bpm - rhr).toDouble() / (maxHr - rhr).coerceAtLeast(1)
                } else {
                    bpm.toDouble() / maxHr.coerceAtLeast(1)
                }
                val idx = when {
                    frac < 0.60 -> 0
                    frac < 0.70 -> 1
                    frac < 0.80 -> 2
                    frac < 0.90 -> 3
                    else -> 4
                }
                sec[idx] += 1.0
                load += (1.0 / 60.0) * weights[idx]
            }
            val strain = if (bpms.isEmpty()) 0.0 else (21.0 * (1.0 - exp(-load / 45.0)) * 10.0).roundToInt() / 10.0
            val total = bpms.size.toDouble().coerceAtLeast(1.0)
            val zones = bounds.mapIndexed { idx, (z, label, range) ->
                HrZone(z, label, range.first, range.second, sec[idx], ((sec[idx] / total) * 1000.0).roundToInt() / 10.0)
            }
            return strain to zones
        }
    }
}
