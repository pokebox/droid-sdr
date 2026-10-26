package cn.pokebox.droidsdr.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * 数字字体。
 *
 * 频率读数要求等宽数字（tabular figures）：如果数字不等宽，调谐时每一位的变化都会
 * 让整个读数左右抖动，长时间盯屏非常刺眼。
 * 这里先用系统 Monospace 兜底；若要更接近仪器面板，把 JetBrains Mono 的 ttf 放进
 * res/font/ 后改成 FontFamily(Font(R.font.jetbrains_mono_regular)) 即可，字号字重不用动。
 */
val NumericFontFamily: FontFamily = FontFamily.Monospace

/** 等宽 + 负字距，让长数字更紧凑；负字距只能配等宽字体，否则会粘连。 */
private fun numeric(size: Int, weight: FontWeight = FontWeight.Light, spacing: Double = -0.02) =
    TextStyle(
        fontFamily = NumericFontFamily,
        fontWeight = weight,
        fontSize = size.sp,
        letterSpacing = (size * spacing).sp,
        lineHeight = (size * 1.1).toInt().sp
    )

data class SdrTypography(
    val freqDisplay: TextStyle = numeric(44, FontWeight.Light, -0.03),
    val freqDisplayTablet: TextStyle = numeric(56, FontWeight.Light, -0.03),
    val freqCompact: TextStyle = numeric(24, FontWeight.Normal, -0.02),
    val freqSmall: TextStyle = numeric(14, FontWeight.Normal, 0.0),
    val title: TextStyle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.sp
    ),
    val sectionHeader: TextStyle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.08.sp
    ),
    val body: TextStyle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp
    ),
    val bodyMedium: TextStyle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp
    ),
    val label: TextStyle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.01.sp
    ),
    val caption: TextStyle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.01.sp
    ),
    /** 滑块标题：13sp Medium，比说明大一档、比正文克制，保证"标题-控件-说明"三档可分。 */
    val controlLabel: TextStyle = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.01.sp
    ),
    /** 滑块读数：等宽数字 + 固定宽度，拖动时数值不会把布局推来推去。 */
    val controlValue: TextStyle = TextStyle(
        fontFamily = NumericFontFamily,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.sp
    ),
    /**
     * 说明文字：11sp 从此只给说明与 caption 用，不再用于标题或读数。
     * 与 [controlLabel] 的 13sp + Medium 形成明确层级，避免"说明和标题一样重"。
     */
    val hint: TextStyle = TextStyle(
        fontSize = 11.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.02.sp
    ),
    val status: TextStyle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.02.sp
    )
)

/** Material 3 组件的排版映射，保证 Switch/Slider/Menu 等内置控件与自绘控件字级一致。 */
val MaterialTypography = Typography(
    displayLarge = numeric(44, FontWeight.Light, -0.03),
    headlineSmall = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold, lineHeight = 24.sp),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium, lineHeight = 22.sp),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Normal, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Normal, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Normal, lineHeight = 16.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, lineHeight = 20.sp),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, lineHeight = 16.sp),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, lineHeight = 14.sp)
)
