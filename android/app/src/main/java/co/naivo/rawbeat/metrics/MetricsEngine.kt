package co.naivo.rawbeat.metrics

import co.naivo.rawbeat.analytics.HrvCalculator
import co.naivo.rawbeat.data.DailyMetricRow
import co.naivo.rawbeat.data.UserProfile
import kotlin.math.roundToInt

data class RollingBaselines(
    val daysAvailable: Int,
    val avgHrvMs: Double,
    val avgRhrBpm: Double,
    val avgRespRate: Double,
    val avgSkinTempDeltaC: Double,
    val isCalibrated: Boolean,
)

object MetricsEngine {

    /**
     * Stress / Arousal Monitor (0.0 – 3.0 scale):
     * 5-minute rolling HRV drop vs calm baseline while still.
     */
    fun computeStressScore(
        currentRmssdMs: Double?,
        baselineRmssdMs: Double,
        isMoving: Boolean = false,
    ): Double {
        if (currentRmssdMs == null || baselineRmssdMs <= 0.0) return 0.9
        if (isMoving) return 1.1
        val dropRatio = (baselineRmssdMs - currentRmssdMs) / baselineRmssdMs
        val raw = when {
            dropRatio <= -0.10 -> 0.4 // Restorative / high parasympathetic
            dropRatio <= 0.05 -> 0.9
            dropRatio <= 0.25 -> 1.6
            dropRatio <= 0.45 -> 2.3
            else -> 2.85
        }
        return (raw * 10.0).roundToInt() / 10.0
    }

    /**
     * Estimated Energy Burn (kcal) using Keytel HR-based expenditure formula
     * over the available samples (scaled cleanly to active duration).
     */
    fun estimateEnergyBurnKcal(bpms: List<Int>, profile: UserProfile, bmrScaleHours: Double = 24.0): Int {
        val isMale = profile.sex.equals("male", ignoreCase = true)
        val bmr = if (isMale) {
            10.0 * profile.weightKg + 6.25 * 175.0 - 5.0 * profile.age + 5.0
        } else {
            10.0 * profile.weightKg + 6.25 * 165.0 - 5.0 * profile.age - 161.0
        }
        val baseKcal = bmr * (bmrScaleHours / 24.0)
        if (bpms.isEmpty()) return baseKcal.roundToInt()

        val activeMinutes = (bpms.size / 60.0).coerceAtLeast(1.0)
        val avgHr = bpms.average()
        val perMin = if (isMale) {
            (-55.0969 + 0.6309 * avgHr + 0.1988 * profile.weightKg + 0.2017 * profile.age) / 4.184
        } else {
            (-20.4022 + 0.4472 * avgHr - 0.1263 * profile.weightKg + 0.074 * profile.age) / 4.184
        }.coerceAtLeast(0.8)
        return (baseKcal + perMin * activeMinutes).roundToInt()
    }

    /** Open-formula Strain (0–21 logarithmic HR-zone TRIMP) reusing existing HrvCalculator. */
    fun computeStrain(bpms: List<Int>, profile: UserProfile): Double =
        HrvCalculator.computeZonesAndStrain(bpms, maxHr = profile.maxHr, rhr = profile.restingHr).first

    /** Open-formula Recovery (0–100%) comparing HRV, RHR, and Sleep against 7d baselines. */
    fun computeRecoveryPct(
        hrvMs: Double?,
        rhrBpm: Int?,
        sleepPerfPct: Double?,
        baselines: RollingBaselines,
    ): Int {
        val hrvScore = if (hrvMs != null && baselines.avgHrvMs > 0) {
            (hrvMs / baselines.avgHrvMs * 65.0).coerceIn(15.0, 100.0)
        } else 65.0
        val rhrScore = if (rhrBpm != null && baselines.avgRhrBpm > 0) {
            (100.0 - (rhrBpm - baselines.avgRhrBpm) * 6.0).coerceIn(20.0, 100.0)
        } else 70.0
        val sleepScore = sleepPerfPct ?: 75.0
        return (hrvScore * 0.50 + rhrScore * 0.25 + sleepScore * 0.25).roundToInt().coerceIn(5, 100)
    }

    fun computeRollingBaselines(history: List<DailyMetricRow>): RollingBaselines {
        val last7 = history.takeLast(7)
        if (last7.isEmpty()) {
            return RollingBaselines(
                daysAvailable = 0,
                avgHrvMs = 62.0,
                avgRhrBpm = 56.0,
                avgRespRate = 14.2,
                avgSkinTempDeltaC = 0.0,
                isCalibrated = false,
            )
        }
        return RollingBaselines(
            daysAvailable = last7.size,
            avgHrvMs = (last7.map { it.avgHrvMs }.average() * 10.0).roundToInt() / 10.0,
            avgRhrBpm = (last7.map { it.rhrBpm }.average() * 10.0).roundToInt() / 10.0,
            avgRespRate = (last7.map { it.respRateBrpm }.average() * 10.0).roundToInt() / 10.0,
            avgSkinTempDeltaC = (last7.map { it.skinTempDeltaC }.average() * 100.0).roundToInt() / 100.0,
            isCalibrated = last7.size >= 7,
        )
    }
}
