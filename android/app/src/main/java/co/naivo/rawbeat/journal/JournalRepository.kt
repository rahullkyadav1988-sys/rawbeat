package co.naivo.rawbeat.journal

import co.naivo.rawbeat.data.DailyMetricRow
import co.naivo.rawbeat.data.JournalEntryRow
import java.time.LocalDate
import kotlin.math.roundToInt

data class HabitOption(val id: String, val label: String, val emoji: String)

data class HabitCorrelationCard(
    val habitId: String,
    val label: String,
    val emoji: String,
    val count: Int,
    val hrvDeltaPct: Double,
    val rhrDeltaBpm: Double,
)

object JournalRepository {
    val NIGHTLY_HABITS = listOf(
        HabitOption("caffeine", "Caffeine", "☕"),
        HabitOption("alcohol", "Alcohol", "🍷"),
        HabitOption("late_meal", "Late Meal", "🍽"),
        HabitOption("hard_workout", "Hard Workout", "🏋"),
        HabitOption("magnesium", "Magnesium", "💊"),
        HabitOption("stressful_day", "Stressful Day", "⚡"),
        HabitOption("screen_late", "Screen Late", "📱"),
    )

    /**
     * Automatically correlates nightly journal habits with next-morning HRV % and RHR bpm deltas.
     */
    fun computeCorrelations(
        entries: List<JournalEntryRow>,
        metrics: List<DailyMetricRow>,
    ): List<HabitCorrelationCard> {
        if (entries.isEmpty() || metrics.size < 2) return emptyList()
        val byDate = metrics.associateBy { it.dateIso }
        val overallHrv = metrics.map { it.avgHrvMs }.average().coerceAtLeast(1.0)
        val overallRhr = metrics.map { it.rhrBpm }.average()

        return NIGHTLY_HABITS.mapNotNull { h ->
            val nextMorningMetrics = entries.mapNotNull { e ->
                if (!e.habits.contains(h.id)) return@mapNotNull null
                val nextDay = runCatching { LocalDate.parse(e.entryDate).plusDays(1).toString() }.getOrNull()
                nextDay?.let { byDate[it] } ?: byDate[e.entryDate]
            }
            if (nextMorningMetrics.isEmpty()) return@mapNotNull null
            val avgHrv = nextMorningMetrics.map { it.avgHrvMs }.average()
            val avgRhr = nextMorningMetrics.map { it.rhrBpm }.average()
            val hrvPct = (((avgHrv - overallHrv) / overallHrv) * 100.0 * 10.0).roundToInt() / 10.0
            val rhrDelta = ((avgRhr - overallRhr) * 10.0).roundToInt() / 10.0
            HabitCorrelationCard(h.id, h.label, h.emoji, nextMorningMetrics.size, hrvPct, rhrDelta)
        }
    }
}
