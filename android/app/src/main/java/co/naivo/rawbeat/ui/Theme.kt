package co.naivo.rawbeat.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

data class RawBeatPalette(
    val isDark: Boolean,
    val bg: Color,
    val card: Color,
    val cardSubtle: Color,
    val cardBorder: Color,
    val textPrimary: Color,
    val textMuted: Color,
    val recovery: Color,
    val amber: Color,
    val strain: Color,
    val sleep: Color,
    val cyan: Color,
    val danger: Color,
    val stageAwake: Color,
    val stageLight: Color,
    val stageDeep: Color,
    val stageRem: Color,
)

object RawBeatColors {
    val Obsidian = Color(0xFF05070A)
    val Card = Color(0xFF0C1017)
    val CardBorder = Color(0x18FFFFFF)
    val TextPrimary = Color(0xFFF3F6FB)
    val TextMuted = Color(0xFF8B9AB0)
    val Recovery = Color(0xFF10D97D)
    val Amber = Color(0xFFF5A623)
    val Strain = Color(0xFF2E8CFF)
    val Sleep = Color(0xFF7C6AFF)
    val Cyan = Color(0xFF00E5FF)
    val Danger = Color(0xFFFF3B5C)

    val DarkPalette = RawBeatPalette(
        isDark = true,
        bg = Color(0xFF070A10),
        card = Color(0xFF101622),
        cardSubtle = Color(0xFF161E2E),
        cardBorder = Color(0x22FFFFFF),
        textPrimary = Color(0xFFF3F6FB),
        textMuted = Color(0xFF94A3B8),
        recovery = Color(0xFF10D97D),
        amber = Color(0xFFF5A623),
        strain = Color(0xFF3B82F6),
        sleep = Color(0xFF8B5CF6),
        cyan = Color(0xFF00E5FF),
        danger = Color(0xFFFF4D6D),
        stageAwake = Color(0xFFF59E0B),
        stageLight = Color(0xFF60A5FA),
        stageDeep = Color(0xFF4F46E5),
        stageRem = Color(0xFF2DD4BF),
    )

    val LightPalette = RawBeatPalette(
        isDark = false,
        bg = Color(0xFFF4F7FB),
        card = Color(0xFFFFFFFF),
        cardSubtle = Color(0xFFEFF4FA),
        cardBorder = Color(0xFFE2E8F0),
        textPrimary = Color(0xFF0F172A),
        textMuted = Color(0xFF475569),
        recovery = Color(0xFF059669),
        amber = Color(0xFFD97706),
        strain = Color(0xFF2563EB),
        sleep = Color(0xFF7C3AED),
        cyan = Color(0xFF0284C7),
        danger = Color(0xFFE11D48),
        stageAwake = Color(0xFFF59E0B),
        stageLight = Color(0xFF3B82F6),
        stageDeep = Color(0xFF4338CA),
        stageRem = Color(0xFF0D9488),
    )
}

val LocalRawBeatPalette = staticCompositionLocalOf { RawBeatColors.DarkPalette }

private val DarkScheme = darkColorScheme(
    background = RawBeatColors.DarkPalette.bg,
    surface = RawBeatColors.DarkPalette.card,
    primary = RawBeatColors.DarkPalette.cyan,
    secondary = RawBeatColors.DarkPalette.strain,
    onBackground = RawBeatColors.DarkPalette.textPrimary,
    onSurface = RawBeatColors.DarkPalette.textPrimary,
)

private val LightScheme = lightColorScheme(
    background = RawBeatColors.LightPalette.bg,
    surface = RawBeatColors.LightPalette.card,
    primary = RawBeatColors.LightPalette.strain,
    secondary = RawBeatColors.LightPalette.recovery,
    onBackground = RawBeatColors.LightPalette.textPrimary,
    onSurface = RawBeatColors.LightPalette.textPrimary,
)

@Composable
fun RawBeatTheme(darkMode: Boolean = true, content: @Composable () -> Unit) {
    val palette = if (darkMode) RawBeatColors.DarkPalette else RawBeatColors.LightPalette
    val scheme = if (darkMode) DarkScheme else LightScheme
    CompositionLocalProvider(LocalRawBeatPalette provides palette) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
