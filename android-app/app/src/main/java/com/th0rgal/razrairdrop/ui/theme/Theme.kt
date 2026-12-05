package com.th0rgal.razrairdrop.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

@Immutable
data class OrbPalette(
    val bg: Color,
    val surface: Color,
    val surfaceHover: Color,
    val border: Color,
    val fgStrong: Color,
    val fgMuted: Color,
    val fgSubtle: Color,
    val green: Color,
    val blue: Color,
    val amber: Color,
    val red: Color,
    val isDark: Boolean,
)

val DarkOrbPalette = OrbPalette(
    bg = Color(0xFF141414),
    surface = Color(0xFF181818),
    surfaceHover = Color(0xFF1E1E1E),
    border = Color(0xFF262626),
    fgStrong = Color(0xFFF4F4F5),
    fgMuted = Color(0xFF8E8E93),
    fgSubtle = Color(0xFF636366),
    green = Color(0xFF199E70),
    blue = Color(0xFF86AEE4),
    amber = Color(0xFFC98500),
    red = Color(0xFFE05D5D),
    isDark = true,
)

val LightOrbPalette = OrbPalette(
    bg = Color(0xFFF5F6F8),
    surface = Color(0xFFFFFFFF),
    surfaceHover = Color(0xFFECEEF2),
    border = Color(0xFFDCE0E6),
    fgStrong = Color(0xFF111318),
    fgMuted = Color(0xFF5A6070),
    fgSubtle = Color(0xFF8890A0),
    green = Color(0xFF10855B),
    blue = Color(0xFF2D6FD1),
    amber = Color(0xFFB37400),
    red = Color(0xFFCC3B3B),
    isDark = false,
)

val LocalOrbPalette = staticCompositionLocalOf { DarkOrbPalette }

private val DarkColorScheme = darkColorScheme(
    primary = DarkOrbPalette.fgStrong,
    onPrimary = DarkOrbPalette.bg,
    secondary = DarkOrbPalette.blue,
    onSecondary = DarkOrbPalette.bg,
    background = DarkOrbPalette.bg,
    onBackground = DarkOrbPalette.fgStrong,
    surface = DarkOrbPalette.surface,
    onSurface = DarkOrbPalette.fgStrong,
    surfaceVariant = DarkOrbPalette.surfaceHover,
    onSurfaceVariant = DarkOrbPalette.fgMuted,
    outline = DarkOrbPalette.border,
    error = DarkOrbPalette.red,
    onError = Color.White,
)

private val LightColorScheme = lightColorScheme(
    primary = LightOrbPalette.fgStrong,
    onPrimary = Color.White,
    secondary = LightOrbPalette.blue,
    onSecondary = Color.White,
    background = LightOrbPalette.bg,
    onBackground = LightOrbPalette.fgStrong,
    surface = LightOrbPalette.surface,
    onSurface = LightOrbPalette.fgStrong,
    surfaceVariant = LightOrbPalette.surfaceHover,
    onSurfaceVariant = LightOrbPalette.fgMuted,
    outline = LightOrbPalette.border,
    error = LightOrbPalette.red,
    onError = Color.White,
)

private val AppTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 21.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.8.sp,
    ),
)

// Material 3 shape scale (extra-small 4, small 8, medium 12, large 16, extra-large 28 dp).
private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/**
 * Derives the app's layout palette from a Material 3 [ColorScheme] so that screens written against
 * [OrbPalette] follow Material You (dynamic) colors. Semantic status accents (green/blue/amber)
 * stay fixed per light/dark so their meaning does not change with the wallpaper; error follows the
 * scheme.
 */
private fun paletteFrom(cs: ColorScheme, fixed: OrbPalette): OrbPalette = fixed.copy(
    bg = cs.surface,
    surface = cs.surfaceContainerLow,
    surfaceHover = cs.surfaceContainerHighest,
    border = cs.outlineVariant,
    fgStrong = cs.onSurface,
    fgMuted = cs.onSurfaceVariant,
    // Keep small secondary text above 4.5:1: a slightly softened onSurfaceVariant, not `outline`.
    fgSubtle = lerp(cs.onSurfaceVariant, cs.surface, 0.18f),
    red = cs.error,
)

/** Default app-wide UI scale (105%): scales both layout (dp) and text (sp) on top of system settings. */
const val DEFAULT_UI_SCALE = 1.05f

@Composable
fun RazrAirDropTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    uiScale: Float = DEFAULT_UI_SCALE,
    content: @Composable () -> Unit,
) {
    val fixed = if (darkTheme) DarkOrbPalette else LightOrbPalette
    val context = LocalContext.current
    val useDynamic = dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val colorScheme = when {
        useDynamic && darkTheme -> dynamicDarkColorScheme(context)
        useDynamic -> dynamicLightColorScheme(context)
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }
    val palette = if (useDynamic) paletteFrom(colorScheme, fixed) else fixed
    val base = LocalDensity.current
    val density = remember(base, uiScale) { Density(base.density * uiScale, base.fontScale * uiScale) }
    CompositionLocalProvider(LocalOrbPalette provides palette, LocalDensity provides density) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AppTypography,
            shapes = AppShapes,
            content = content,
        )
    }
}
