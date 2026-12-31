package co.naivo.rawbeat.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object RawBeatColors {
    val Obsidian = Color(0xFF05070A)
    val Card = Color(0xFF0C1017)
    val CardBorder = Color(0x14FFFFFF)
    val TextPrimary = Color(0xFFF3F6FB)
    val TextMuted = Color(0xFF8B9AB0)
    val Recovery = Color(0xFF10D97D)
    val Amber = Color(0xFFF5A623)
    val Strain = Color(0xFF2E8CFF)
    val Sleep = Color(0xFF7C6AFF)
    val Cyan = Color(0xFF00E5FF)
    val Danger = Color(0xFFFF3B5C)
}

private val DarkScheme = darkColorScheme(
    background = RawBeatColors.Obsidian,
    surface = RawBeatColors.Card,
    primary = RawBeatColors.Cyan,
    secondary = RawBeatColors.Strain,
    onBackground = RawBeatColors.TextPrimary,
    onSurface = RawBeatColors.TextPrimary,
)

@Composable
fun RawBeatTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkScheme, content = content)
}
