package dev.watchlink.app

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.expressiveLightColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/**
 * Pure Material 3 Expressive theming, as in the official
 * MaterialExpressiveTheme API reference:
 * - light: expressiveLightColorScheme() (the Expressive baseline palette)
 * - dark: darkColorScheme() (the Expressive palette is light-only, so the
 *   official guidance is the baseline dark scheme for dark theme)
 * - dynamic color on Android 12+ when available
 * - motion: MotionScheme.expressive() (spring-based Expressive motion)
 * Expressive shapes/typography defaults of MaterialExpressiveTheme are
 * used as-is; no custom colors or hand-rolled widgets.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun WatchLinkTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colorScheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dark ->
            dynamicDarkColorScheme(context)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> expressiveLightColorScheme()
    }
    MaterialExpressiveTheme(
        colorScheme = colorScheme,
        motionScheme = MotionScheme.expressive(),
        // Liquid Glass (v1.3.0): generous continuous corners everywhere.
        shapes = Shapes(
            extraSmall = RoundedCornerShape(12.dp),
            small = RoundedCornerShape(16.dp),
            medium = RoundedCornerShape(20.dp),
            large = RoundedCornerShape(24.dp),
            extraLarge = RoundedCornerShape(28.dp)
        ),
        content = content
    )
}
