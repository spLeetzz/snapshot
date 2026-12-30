package app.snapshot.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

@Immutable
data class SnapshotPalette(
    val keptSpan: Color,
    val absentSpan: Color,
    val detectionStroke: Color,
    val lockGreen: Color,
    val anomaly: Color,
    val anomalyContainer: Color,
    val onAnomalyContainer: Color,
    val cutRed: Color,
)

private val LightPalette = SnapshotPalette(
    keptSpan = Color(0xFF188038),
    absentSpan = Color(0xFFD93025),
    detectionStroke = Color(0xFF1A73E8),
    lockGreen = Color(0xFF188038),
    anomaly = Color(0xFFF29900),
    anomalyContainer = Color(0xFFFEF7E0),
    onAnomalyContainer = Color(0xFF7A4B00),
    cutRed = Color(0xFFD93025),
)

private val DarkPalette = SnapshotPalette(
    keptSpan = Color(0xFF81C995),
    absentSpan = Color(0xFFF28B82),
    detectionStroke = Color(0xFF8AB4F8),
    lockGreen = Color(0xFF81C995),
    anomaly = Color(0xFFFDD663),
    anomalyContainer = Color(0xFF3D2E00),
    onAnomalyContainer = Color(0xFFFDD663),
    cutRed = Color(0xFFF28B82),
)

val LocalSnapshotPalette = staticCompositionLocalOf { LightPalette }

private val LightColors = lightColorScheme(
    primary = Color(0xFF1A73E8),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE8F0FE),
    onPrimaryContainer = Color(0xFF174EA6),
    inversePrimary = Color(0xFF8AB4F8),
    secondary = Color(0xFF188038),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE6F4EA),
    onSecondaryContainer = Color(0xFF0D652D),
    tertiary = Color(0xFFF29900),
    onTertiary = Color(0xFF202124),
    tertiaryContainer = Color(0xFFFEF7E0),
    onTertiaryContainer = Color(0xFF7A4B00),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF202124),
    surface = Color(0xFFF8F9FA),
    onSurface = Color(0xFF202124),
    surfaceVariant = Color(0xFFF1F3F4),
    onSurfaceVariant = Color(0xFF5F6368),
    surfaceTint = Color(0xFF1A73E8),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFF1F3F4),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8F9FA),
    surfaceContainer = Color(0xFFF8F9FA),
    surfaceContainerHigh = Color(0xFFF1F3F4),
    surfaceContainerHighest = Color(0xFFE8EAED),
    inverseSurface = Color(0xFF202124),
    inverseOnSurface = Color(0xFFF1F3F4),
    outline = Color(0xFFDADCE0),
    outlineVariant = Color(0xFFE8EAED),
    error = Color(0xFFD93025),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFCE8E6),
    onErrorContainer = Color(0xFFA50E0E),
    scrim = Color(0xFF000000),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8AB4F8),
    onPrimary = Color(0xFF0B2A55),
    primaryContainer = Color(0xFF1E3A5F),
    onPrimaryContainer = Color(0xFFD2E3FC),
    inversePrimary = Color(0xFF1A73E8),
    secondary = Color(0xFF81C995),
    onSecondary = Color(0xFF0D652D),
    secondaryContainer = Color(0xFF1E3A2B),
    onSecondaryContainer = Color(0xFFCEEAD6),
    tertiary = Color(0xFFFDD663),
    onTertiary = Color(0xFF3D2E00),
    tertiaryContainer = Color(0xFF3D2E00),
    onTertiaryContainer = Color(0xFFFDD663),
    background = Color(0xFF111315),
    onBackground = Color(0xFFE8EAED),
    surface = Color(0xFF1B1F23),
    onSurface = Color(0xFFE8EAED),
    surfaceVariant = Color(0xFF23282D),
    onSurfaceVariant = Color(0xFF9AA0A6),
    surfaceTint = Color(0xFF8AB4F8),
    surfaceBright = Color(0xFF23282D),
    surfaceDim = Color(0xFF111315),
    surfaceContainerLowest = Color(0xFF0D0F11),
    surfaceContainerLow = Color(0xFF171A1D),
    surfaceContainer = Color(0xFF1B1F23),
    surfaceContainerHigh = Color(0xFF23282D),
    surfaceContainerHighest = Color(0xFF2C3238),
    inverseSurface = Color(0xFFE8EAED),
    inverseOnSurface = Color(0xFF202124),
    outline = Color(0xFF3C4043),
    outlineVariant = Color(0xFF2A2F34),
    error = Color(0xFFF28B82),
    onError = Color(0xFF5C0F0B),
    errorContainer = Color(0xFF5C0F0B),
    onErrorContainer = Color(0xFFF9DEDC),
    scrim = Color(0xFF000000),
)

private val SnapshotTypography = Typography(
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    bodyLarge = TextStyle(
        fontSize = 15.sp,
        lineHeight = 21.sp,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 18.sp,
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
    ),
)

@Composable
fun SnapshotTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colors = if (darkTheme) DarkColors else LightColors
    val palette = if (darkTheme) DarkPalette else LightPalette
    CompositionLocalProvider(LocalSnapshotPalette provides palette) {
        MaterialTheme(
            colorScheme = colors,
            typography = SnapshotTypography,
            content = content,
        )
    }
}
