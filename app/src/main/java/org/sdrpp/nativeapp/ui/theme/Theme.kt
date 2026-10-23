package org.sdrpp.nativeapp.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration

val LocalSdrColors = staticCompositionLocalOf { DarkColors }
val LocalSdrChart = staticCompositionLocalOf { DefaultChartColors }
val LocalSdrType = staticCompositionLocalOf { SdrTypography() }
val LocalSdrDimens = staticCompositionLocalOf { PhoneDimens }

/** 设计 token 的统一入口，组件内写 `SdrTheme.colors.accentPrimary` 而不是硬编码色值。 */
object SdrTheme {
    val colors: SdrColors
        @Composable @ReadOnlyComposable get() = LocalSdrColors.current
    val chart: ChartColors
        @Composable @ReadOnlyComposable get() = LocalSdrChart.current
    val type: SdrTypography
        @Composable @ReadOnlyComposable get() = LocalSdrType.current
    val dimen: SdrDimens
        @Composable @ReadOnlyComposable get() = LocalSdrDimens.current
}

/**
 * 主题包装。
 *
 * @param darkTheme 显式主题偏好；null 表示跟随系统。
 * @param tablet 传入是否为大屏，用于切换间距档位。
 */
@Composable
fun SdrTheme(
    darkTheme: Boolean? = null,
    tablet: Boolean = false,
    content: @Composable () -> Unit
) {
    val useDark = darkTheme ?: isSystemInDarkTheme()
    val colors = if (useDark) DarkColors else LightColors
    val dimens = if (tablet) TabletDimens else PhoneDimens

    // 把自定义 token 映射进 Material 3 的 colorScheme，
    // 这样 Switch / Slider / DropdownMenu 等内置组件自动继承，不必逐个覆写。
    val scheme = if (useDark) {
        darkColorScheme(
            primary = colors.accentPrimary,
            onPrimary = colors.textOnAccent,
            primaryContainer = colors.accentSubtle,
            onPrimaryContainer = colors.accentPrimary,
            secondary = colors.accentPrimary,
            onSecondary = colors.textOnAccent,
            background = colors.bgBase,
            onBackground = colors.textPrimary,
            surface = colors.bgSurface,
            onSurface = colors.textPrimary,
            surfaceVariant = colors.bgSurfaceRaised,
            onSurfaceVariant = colors.textSecondary,
            surfaceContainer = colors.bgSurface,
            surfaceContainerHigh = colors.bgSurfaceRaised,
            surfaceContainerHighest = colors.bgOverlay,
            surfaceContainerLow = colors.bgSunken,
            outline = colors.borderDefault,
            outlineVariant = colors.borderSubtle,
            error = colors.danger,
            onError = Color.White,
            errorContainer = colors.dangerBg,
            onErrorContainer = colors.danger
        )
    } else {
        lightColorScheme(
            primary = colors.accentPrimary,
            onPrimary = colors.textOnAccent,
            primaryContainer = colors.accentSubtle,
            onPrimaryContainer = colors.accentPrimary,
            secondary = colors.accentPrimary,
            onSecondary = colors.textOnAccent,
            background = colors.bgBase,
            onBackground = colors.textPrimary,
            surface = colors.bgSurface,
            onSurface = colors.textPrimary,
            surfaceVariant = colors.bgSurfaceRaised,
            onSurfaceVariant = colors.textSecondary,
            surfaceContainer = colors.bgSurface,
            surfaceContainerHigh = colors.bgSurfaceRaised,
            surfaceContainerHighest = colors.bgOverlay,
            surfaceContainerLow = colors.bgSunken,
            outline = colors.borderDefault,
            outlineVariant = colors.borderSubtle,
            error = colors.danger,
            onError = Color.White,
            errorContainer = colors.dangerBg,
            onErrorContainer = colors.danger
        )
    }

    CompositionLocalProvider(
        LocalSdrColors provides colors,
        LocalSdrChart provides DefaultChartColors,
        LocalSdrType provides SdrTypography(),
        LocalSdrDimens provides dimens
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = MaterialTypography,
            content = content
        )
    }
}

/** 判断是否走平板间距档：与 WindowSizeClass 的 expanded 阈值保持一致（840dp）。 */
@Composable
/**
 * 是否用"横屏宽布局"（左栏 + 频谱）。
 *
 * 不再区分手机/平板——两者用同一套规则，只看**朝向和可用宽度**：
 * 横过来、且宽度够放一个 300dp 的左栏，就用宽布局；否则用竖屏的上下布局。
 * 手机竖屏 548dp、横屏 1207dp；平板竖屏 807dp、横屏 1143dp——都符合直觉。
 */
fun useWideLayout(): Boolean {
    val cfg = LocalConfiguration.current
    return cfg.screenWidthDp > cfg.screenHeightDp && cfg.screenWidthDp >= 700
}
