package com.peecock.ymusic.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.peecock.ymusic.R
import com.peecock.ymusic.data.model.ThemeMode
import kotlin.math.abs

// Mornye Palette Tokens
val MornyeViolet = Color(0xFF8373FF)
val MornyeVioletDeep = Color(0xFF5D4CEB)
val MornyeVioletContainer = Color(0xFF231D4B)
val MornyeAqua = Color(0xFF3BD6C6)
val MornyeAquaContainer = Color(0xFF103536)
val MornyeRose = Color(0xFFFF5A7E)

val ObsidianCanvas = Color(0xFF0A0C12)
val ObsidianSurface = Color(0xFF131620)
val ObsidianSurfaceElevated = Color(0xFF1B1F2E)
val ObsidianOutline = Color(0xFF2A3044)
val TextPrimaryDark = Color(0xFFF5F7FC)
val TextSecondaryDark = Color(0xFF9BA3BC)

val AmoledCanvas = Color(0xFF000000)
val AmoledSurface = Color(0xFF0C0E14)
val AmoledSurfaceElevated = Color(0xFF151822)

val PorcelainCanvas = Color(0xFFF6F7FB)
val PorcelainSurface = Color(0xFFFFFFFF)
val PorcelainSurfaceElevated = Color(0xFFECEFF7)
val TextPrimaryLight = Color(0xFF121521)
val TextSecondaryLight = Color(0xFF5D657C)

val DisplayFontFamily = FontFamily(
    Font(R.font.plus_jakarta_sans, FontWeight.Normal),
    Font(R.font.plus_jakarta_sans, FontWeight.Medium),
    Font(R.font.plus_jakarta_sans, FontWeight.SemiBold),
    Font(R.font.plus_jakarta_sans, FontWeight.Bold)
)

val BodyFontFamily = FontFamily(
    Font(R.font.inter, FontWeight.Normal),
    Font(R.font.inter, FontWeight.Medium),
    Font(R.font.inter, FontWeight.SemiBold)
)

private val MornyeDarkColorScheme = darkColorScheme(
    primary = MornyeViolet,
    onPrimary = Color.White,
    primaryContainer = MornyeVioletContainer,
    onPrimaryContainer = Color(0xFFE3DFFF),
    secondary = MornyeAqua,
    onSecondary = Color(0xFF03211E),
    secondaryContainer = MornyeAquaContainer,
    onSecondaryContainer = Color(0xFFC0F7F0),
    tertiary = MornyeRose,
    onTertiary = Color.White,
    background = ObsidianCanvas,
    onBackground = TextPrimaryDark,
    surface = ObsidianSurface,
    onSurface = TextPrimaryDark,
    surfaceVariant = ObsidianSurfaceElevated,
    onSurfaceVariant = TextSecondaryDark,
    outline = ObsidianOutline,
    outlineVariant = Color(0xFF1F2436),
    error = Color(0xFFFF6B7A),
    onError = Color(0xFF2B0008),
    surfaceContainerLow = Color(0xFF0F121A),
    surfaceContainer = ObsidianSurface,
    surfaceContainerHigh = ObsidianSurfaceElevated,
    surfaceContainerHighest = Color(0xFF23283B)
)

private val AmoledColorScheme = MornyeDarkColorScheme.copy(
    background = AmoledCanvas,
    surface = AmoledSurface,
    surfaceVariant = AmoledSurfaceElevated,
    surfaceContainerLow = Color(0xFF06070A),
    surfaceContainer = AmoledSurface,
    surfaceContainerHigh = AmoledSurfaceElevated,
    surfaceContainerHighest = Color(0xFF1D2130),
    outlineVariant = Color(0xFF181C29)
)

private val MornyeLightColorScheme = lightColorScheme(
    primary = MornyeVioletDeep,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE6E2FF),
    onPrimaryContainer = Color(0xFF1E145C),
    secondary = Color(0xFF00877A),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFC9F2EC),
    onSecondaryContainer = Color(0xFF002D28),
    tertiary = Color(0xFFE03E63),
    onTertiary = Color.White,
    background = PorcelainCanvas,
    onBackground = TextPrimaryLight,
    surface = PorcelainSurface,
    onSurface = TextPrimaryLight,
    surfaceVariant = PorcelainSurfaceElevated,
    onSurfaceVariant = TextSecondaryLight,
    outline = Color(0xFFD2D8E8),
    outlineVariant = Color(0xFFE3E7F2),
    error = Color(0xFFD9304F),
    onError = Color.White,
    surfaceContainerLow = Color(0xFFF1F3F9),
    surfaceContainer = PorcelainSurface,
    surfaceContainerHigh = PorcelainSurfaceElevated,
    surfaceContainerHighest = Color(0xFFE2E6F2)
)

private val TrackAmbientPalette = listOf(
    Color(0xFF312468),
    Color(0xFF183A4A),
    Color(0xFF4A1E38),
    Color(0xFF1F365C),
    Color(0xFF3E295A),
    Color(0xFF1B433B),
    Color(0xFF4B2825)
)

fun dynamicAmbientColorFor(seed: String): Color {
    val idx = abs(seed.hashCode()) % TrackAmbientPalette.size
    return TrackAmbientPalette[idx]
}

val YMusicTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.6).sp
    ),
    headlineMedium = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.4).sp
    ),
    headlineSmall = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp
    ),
    titleLarge = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp
    ),
    titleMedium = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp
    ),
    titleSmall = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 18.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp
    ),
    labelLarge = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp
    ),
    labelMedium = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelSmall = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp
    )
)

val YMusicShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

@Composable
fun YMusicTheme(
    themeMode: ThemeMode = ThemeMode.MORNYE_DARK,
    content: @Composable () -> Unit
) {
    val scheme = when (themeMode) {
        ThemeMode.MORNYE_DARK -> MornyeDarkColorScheme
        ThemeMode.AMOLED_BLACK -> AmoledColorScheme
        ThemeMode.MORNYE_LIGHT -> MornyeLightColorScheme
    }
    MaterialTheme(
        colorScheme = scheme,
        typography = YMusicTypography,
        shapes = YMusicShapes,
        content = content
    )
}
