// [FORK-OWNED: theme-vazirmatn-accent]
package com.jarves.mh.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.jarves.mh.R

/** @deprecated Use MaterialTheme.colorScheme.primary — kept as purple fallback only. */
val PocketOrange = Color(0xFFB39DDB)
val PocketBlue = Color(0xFF4C8DFF)
val PocketGreen = Color(0xFF2ECC71)
val PocketBackground = Color(0xFF0B0F14)
val PocketSurface = Color(0xFF131821)
val PocketSurfaceVariant = Color(0xFF1B222D)
val PocketOutline = Color(0xFF647084)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFB39DDB),
    onPrimary = Color(0xFF241107),
    primaryContainer = Color(0xFF42281D),
    onPrimaryContainer = Color(0xFFFFDDCC),
    secondary = PocketBlue,
    onSecondary = Color(0xFF001F58),
    tertiary = PocketGreen,
    onTertiary = Color(0xFF00391E),
    background = PocketBackground,
    onBackground = Color(0xFFE6EDF3),
    surface = PocketSurface,
    onSurface = Color(0xFFE6EDF3),
    surfaceVariant = PocketSurfaceVariant,
    onSurfaceVariant = Color(0xFF9AA0A6),
    outline = PocketOutline,
    outlineVariant = Color(0xFF333B4A),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF9575CD),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFE0D2),
    onPrimaryContainer = Color(0xFF451A08),
    secondary = Color(0xFF3366CC),
    onSecondary = Color(0xFFFFFFFF),
    tertiary = Color(0xFF1B8A5A),
    onTertiary = Color(0xFFFFFFFF),
    background = Color(0xFFF6F8FA),
    onBackground = Color(0xFF1F2328),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1F2328),
    surfaceVariant = Color(0xFFEAEFF5),
    onSurfaceVariant = Color(0xFF57606A),
    outline = Color(0xFFD0D7DE),
    outlineVariant = Color(0xFFD8DEE4),
)





/**
 * App-wide Vazirmatn. Backed by [com.jarves.mh.VazirmatnFonts] (assets, loaded in Application).
 * Do not use Font(R.font.*) here — resource font resolution can silently fall back to system.
 */
val VazirmatnFamily: FontFamily
    get() = com.jarves.mh.VazirmatnFonts.family

fun buildVazirTypography(family: FontFamily = VazirmatnFamily): Typography {
    fun s(
        size: androidx.compose.ui.unit.TextUnit,
        lh: androidx.compose.ui.unit.TextUnit,
        w: FontWeight,
        ls: androidx.compose.ui.unit.TextUnit = 0.sp,
    ) = TextStyle(
        fontFamily = family,
        fontWeight = w,
        fontSize = size,
        lineHeight = lh,
        letterSpacing = ls,
    )
    return Typography(
        displayLarge = s(57.sp, 64.sp, FontWeight.Normal),
        displayMedium = s(45.sp, 52.sp, FontWeight.Normal),
        displaySmall = s(36.sp, 44.sp, FontWeight.Normal),
        headlineLarge = s(32.sp, 40.sp, FontWeight.Bold),
        headlineMedium = s(28.sp, 36.sp, FontWeight.Bold),
        headlineSmall = s(24.sp, 32.sp, FontWeight.Bold),
        titleLarge = s(22.sp, 28.sp, FontWeight.Bold),
        titleMedium = s(16.sp, 24.sp, FontWeight.SemiBold, 0.15.sp),
        titleSmall = s(14.sp, 20.sp, FontWeight.SemiBold, 0.1.sp),
        bodyLarge = s(16.sp, 24.sp, FontWeight.Normal, 0.5.sp),
        bodyMedium = s(14.sp, 20.sp, FontWeight.Normal, 0.25.sp),
        bodySmall = s(12.sp, 16.sp, FontWeight.Normal, 0.4.sp),
        labelLarge = s(14.sp, 20.sp, FontWeight.SemiBold, 0.1.sp),
        labelMedium = s(12.sp, 16.sp, FontWeight.SemiBold, 0.5.sp),
        labelSmall = s(11.sp, 16.sp, FontWeight.Medium, 0.5.sp),
    )
}

enum class AccentColor(
    val id: String,
    val dark: Color,
    val light: Color,
) {
    DEFAULT("default", Color(0xFFB39DDB), Color(0xFF9575CD)),
    CLAUDE("claude", Color(0xFFD97757), Color(0xFFC45C3E)),
    DEEPSEEK("deepseek", Color(0xFF4C8DFF), Color(0xFF3366CC)),
    ANTIGRAVITY("antigravity", Color(0xFF34A853), Color(0xFF1B8A5A)),
    ORANGE("orange", Color(0xFFFF6B2C), Color(0xFFD85A20)),
    ;
    companion object {
        fun fromId(value: String?): AccentColor =
            entries.firstOrNull {
                it.id.equals(value, ignoreCase = true) || it.name.equals(value, ignoreCase = true)
            } ?: DEFAULT
    }
}

enum class AppThemeMode { SYSTEM, DARK, LIGHT }

private fun darkSchemeFor(accent: Color) = DarkColors.copy(
    primary = accent,
    primaryContainer = accent.copy(alpha = 0.28f),
    onPrimaryContainer = Color(0xFFFFDDCC),
)

private fun lightSchemeFor(accent: Color) = LightColors.copy(
    primary = accent,
    primaryContainer = accent.copy(alpha = 0.18f),
    onPrimary = Color(0xFFFFFFFF),
    onPrimaryContainer = Color(0xFF1A1A1A),
)

@Composable
fun PocketTheme(
    themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    accentColor: AccentColor = AccentColor.DEFAULT,
    languageCode: String = "system",
    content: @Composable () -> Unit,
) {
    val isDark = when (themeMode) {
        AppThemeMode.DARK -> true
        AppThemeMode.LIGHT -> false
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val accent = if (isDark) accentColor.dark else accentColor.light
    // Always assets-backed family (initialized in MhApp)
    val family = VazirmatnFamily
    val typography = buildVazirTypography(family)

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !isDark
            insetsController.isAppearanceLightNavigationBars = !isDark
        }
    }

    MaterialTheme(
        colorScheme = if (isDark) darkSchemeFor(accent) else lightSchemeFor(accent),
        typography = typography,
    ) {
        CompositionLocalProvider(LocalTextStyle provides typography.bodyLarge) {
            content()
        }
    }
}
