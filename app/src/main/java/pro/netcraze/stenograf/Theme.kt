package pro.netcraze.stenograf

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily

val Paper = Color(0xFFF6F1E8)
val PaperCard = Color(0xFFFDFAF4)
val Ink = Color(0xFF2C2824)
val Terracotta = Color(0xFFB4532A)
val TerracottaDeep = Color(0xFF8C3D1C)
val Muted = Color(0xFF6E655D)
val Line = Color(0xFFE4DBCE)
val SoftFill = Color(0xFFF0E7DA)
val OkGreen = Color(0xFF4E7A5C)
val ErrorRed = Color(0xFF9A4D3B)

private val Light = lightColorScheme(
    primary = Terracotta, onPrimary = Color.White,
    primaryContainer = Color(0xFFF3DFD2), onPrimaryContainer = Color(0xFF3F1B0B),
    secondary = Color(0xFF6B5B4D), onSecondary = Color.White,
    secondaryContainer = SoftFill, onSecondaryContainer = Ink,
    background = Paper, onBackground = Ink,
    surface = Paper, onSurface = Ink,
    surfaceVariant = SoftFill, onSurfaceVariant = Muted,
    surfaceContainerLowest = Paper, surfaceContainerLow = Color(0xFFF9F5EC),
    surfaceContainer = Color(0xFFF3EEE4), surfaceContainerHigh = Color(0xFFEDE6DA),
    surfaceContainerHighest = Color(0xFFE7DFD2),
    error = ErrorRed, onError = Color.White,
    outline = Color(0xFF8A8178), outlineVariant = Line,
)

private val Dark = darkColorScheme(
    primary = Color(0xFFE79A71), onPrimary = Color(0xFF3A1808),
    primaryContainer = Color(0xFF5A2A15), onPrimaryContainer = Color(0xFFFFDCCB),
    secondary = Color(0xFFD2BFAF), onSecondary = Color(0xFF34281E),
    secondaryContainer = Color(0xFF3C332B), onSecondaryContainer = Color(0xFFF0E4D6),
    background = Color(0xFF1B1815), onBackground = Color(0xFFF2E9DD),
    surface = Color(0xFF1B1815), onSurface = Color(0xFFF2E9DD),
    surfaceVariant = Color(0xFF38312A), onSurfaceVariant = Color(0xFFCFC3B5),
    surfaceContainerLowest = Color(0xFF151310), surfaceContainerLow = Color(0xFF221E1A),
    surfaceContainer = Color(0xFF27221D), surfaceContainerHigh = Color(0xFF302A24),
    surfaceContainerHighest = Color(0xFF3A332C),
    error = Color(0xFFEBA08B), onError = Color(0xFF4B1509),
    outline = Color(0xFF9B9085), outlineVariant = Color(0xFF443C35),
)

val AppTypography = Typography().let { base ->
    base.copy(
        headlineLarge = base.headlineLarge.copy(fontFamily = FontFamily.Serif),
        headlineMedium = base.headlineMedium.copy(fontFamily = FontFamily.Serif),
        headlineSmall = base.headlineSmall.copy(fontFamily = FontFamily.Serif),
        titleLarge = base.titleLarge.copy(fontFamily = FontFamily.Serif),
    )
}

@Composable
fun StenografTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        typography = AppTypography,
        content = content,
    )
}
