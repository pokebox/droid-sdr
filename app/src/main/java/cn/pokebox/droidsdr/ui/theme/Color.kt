package cn.pokebox.droidsdr.ui.theme

import cn.pokebox.droidsdr.core.i18n.tr

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * 色彩 token。
 *
 * 刻意不使用 Material 3 的 dynamic color：频谱与瀑布本身是高饱和高动态的信息源，
 * 若主色随壁纸变化，会出现"UI 控件的颜色和瀑布里的信号颜色撞色"，用户无法区分
 * 哪一块是控件、哪一块是信号能量；且 tonal palette 无法保证夜间读屏所需的确定性对比度。
 * 因此这里全部显式赋值。
 */
@Immutable
data class SdrColors(
    // 背景层级
    val bgBase: Color,
    val bgSunken: Color,
    val bgSurface: Color,
    val bgSurfaceRaised: Color,
    val bgOverlay: Color,
    val bgHover: Color,
    val bgPressed: Color,
    val bgSelected: Color,

    // 分隔与描边
    val borderSubtle: Color,
    val borderDefault: Color,
    val borderStrong: Color,
    val borderFocus: Color,

    // 文本
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    /**
     * 辅助说明专用（滑块下的那一行解释文字）。
     *
     * 亮度取 [textTertiary] 与 [textSecondary] 之间：说明文字必须能读，但不能抢标题。
     * 关键约束是在 bgSurfaceRaised(#1A2029) 上仍 ≥4.5:1 —— textTertiary 在该底色上
     * 只有 4.24:1，达不到 WCAG AA 的正文标准，所以不能拿它写说明。
     */
    val textHint: Color,
    val textDisabled: Color,
    val textOnAccent: Color,

    // 主强调（UI 层唯一允许的高彩度色相）
    val accentPrimary: Color,
    val accentHover: Color,
    val accentPressed: Color,
    val accentSubtle: Color,

    // 语义
    val success: Color,
    val warning: Color,
    val danger: Color,
    val successBg: Color,
    val warningBg: Color,
    val dangerBg: Color,

    val isDark: Boolean
)

/** 暗色（默认）。夜间与弱光环境是主要场景，破坏暗适应会让用户需要 20 分钟才能恢复夜视。 */
val DarkColors = SdrColors(
    bgBase = Color(0xFF0B0D10),
    bgSunken = Color(0xFF05070A),
    bgSurface = Color(0xFF131820),
    bgSurfaceRaised = Color(0xFF1A2029),
    bgOverlay = Color(0xFF222A35),
    bgHover = Color(0xFF1E252F),
    bgPressed = Color(0xFF28313D),
    bgSelected = Color(0xFF0F2A3B),

    borderSubtle = Color(0xFF1C232C),
    borderDefault = Color(0xFF2B3440),
    borderStrong = Color(0xFF3D4855),
    borderFocus = Color(0xFF58C8E8),

    textPrimary = Color(0xFFE8EDF2),
    textSecondary = Color(0xFF98A3B0),
    textTertiary = Color(0xFF78838F),
    textHint = Color(0xFF8A94A0),
    // 禁用态文字。**两套皮肤故意不同源，别拿"一致性"把它们统一成同一个公式**：
    //   · 暗色：#78838F @40% over bgSurfaceRaised #1A2029 的合成值
    //     R 0.4*0x78+0.6*0x1A=0x40、G 0.4*0x83+0.6*0x20=0x48、B 0.4*0x8F+0.6*0x29=0x52 → #404852
    //     对 #1A2029 的对比度 2.4:1，成立。
    //   · 亮色：#404852 这个公式值在 #FFFFFF 上只有 1.68:1，低于"禁用文字 ≥ 2.0:1"的下限
    //     （用户找不到"这里有个按钮，只是点不动"），所以取刚好过线的截断值 #A8B2BE（2.15:1）。
    // 为什么下限是 2.0 而不是 WCAG 的 4.5：WCAG 1.4.3 豁免 inactive 组件——
    // 禁用态不需要"读得清"，只需要"找得到"。同理禁用态也不得与 textTertiary 同色。
    textDisabled = Color(0xFF404852),
    textOnAccent = Color(0xFF06121A),

    accentPrimary = Color(0xFF58C8E8),
    accentHover = Color(0xFF7BD8F2),
    accentPressed = Color(0xFF3FA8C6),
    accentSubtle = Color(0xFF12303E),

    success = Color(0xFF45C08A),
    warning = Color(0xFFF7C948),
    danger = Color(0xFFF2555A),
    successBg = Color(0xFF0E2A22),
    warningBg = Color(0xFF2E2612),
    dangerBg = Color(0xFF3A1518),

    isDark = true
)

/** 亮色（户外强光）。语义色整体加深，否则在纯白上对比度不足。 */
val LightColors = SdrColors(
    bgBase = Color(0xFFFFFFFF),
    bgSunken = Color(0xFFE9EDF1),
    bgSurface = Color(0xFFF2F5F8),
    bgSurfaceRaised = Color(0xFFFFFFFF),
    bgOverlay = Color(0xFFFFFFFF),
    bgHover = Color(0xFFE9EDF1),
    bgPressed = Color(0xFFDCE2E9),
    bgSelected = Color(0xFFDCF1F8),

    borderSubtle = Color(0xFFE1E6EC),
    borderDefault = Color(0xFFCBD3DC),
    borderStrong = Color(0xFFA7B2BF),
    borderFocus = Color(0xFF0F7A96),

    textPrimary = Color(0xFF0D1218),
    textSecondary = Color(0xFF4C5766),
    textTertiary = Color(0xFF6B7684),
    textHint = Color(0xFF63707E),
    // 见暗色 textDisabled 的注释：这里故意**不是**叠色公式值（那会是 #C4C8CE，仅 1.68:1），
    // 而是"禁用文字对 bgSurfaceRaised ≥ 2.0:1"的截断值。
    textDisabled = Color(0xFFA8B2BE),
    textOnAccent = Color(0xFFFFFFFF),

    accentPrimary = Color(0xFF0F7A96),
    accentHover = Color(0xFF0B6280),
    accentPressed = Color(0xFF084E66),
    accentSubtle = Color(0xFFDCF1F8),

    success = Color(0xFF12784F),
    warning = Color(0xFF8A5A00),
    danger = Color(0xFFC0272D),
    successBg = Color(0xFFE3F4EC),
    warningBg = Color(0xFFFBF0D8),
    dangerBg = Color(0xFFFBE4E5),

    isDark = false
)

/**
 * 禁用态按钮要不要额外画 1dp 边框。
 *
 * 亮色皮肤下 `bgSurfaceRaised` 与 `bgBase` 都是近白（#FFFFFF / #FFFFFF），
 * 禁用按钮把底色换成 bgSurfaceRaised 之后**轮廓直接消失**——那时不只是文字变淡，
 * 而是"按钮没了"。所以亮度差 < 4% 时一律补 1dp `borderDefault` 把边界画出来。
 *
 * 暗色不补：`#1A2029` 与 `#0B0D10` 约 7.7% 的 sRGB 亮度差已经够读出边界，
 * 再加框只会显脏。
 *
 * 用 sRGB 三通道均值而不是线性 luminance：后者在深色区被压得过小，
 * 会把"暗色其实看得出边界"误判成需要描边。
 */
fun SdrColors.disabledButtonNeedsBorder(): Boolean {
    fun avg(c: Color): Float = (c.red + c.green + c.blue) / 3f
    return kotlin.math.abs(avg(bgSurfaceRaised) - avg(bgBase)) < 0.04f
}

/**
 * 图表层颜色。与皮肤解耦：频谱容器在亮色皮肤下仍然是暗岛（#05070A），
 * 因为发光曲线与瀑布色图的起点是近黑，"低能量=看不见"这个物理语义只能在暗底上成立。
 */
@Immutable
data class ChartColors(
    val canvasBg: Color = Color(0xFF05070A),
    val vfo: Color = Color(0xFFFF9E3D),
    val vfoBright: Color = Color(0xFFFFB868),
    val bandFillActive: Color = Color(0x1AFF9E3D),
    val bandFillIdle: Color = Color(0x0FFF9E3D),
    val fftLine: Color = Color(0xFF7FE3F5),
    val fftFillTop: Color = Color(0x2E58C8E8),
    val peakHold: Color = Color(0x99FF9E3D),
    /** FFT Hold 曲线。取一个比峰值线更暗的琥珀色。 */
    val fftHold: Color = Color(0xB3FFD166),
    /** 书签叠加。压暗一点的黄色，免得盖过 VFO 的橙色。 */
    val bookmark: Color = Color(0xCCFFD54F),
    /** 瀑布左侧时间刻度：文字与刻度线。半透明，不压过瀑布本身的数据。 */
    val timeAxisText: Color = Color(0xE6E6EDF3),
    val timeAxisTick: Color = Color(0x99FFFFFF),
    val grid: Color = Color(0x24FFFFFF),
    val rulerTick: Color = Color(0xFF3D4855),
    val threshold: Color = Color(0xFF78838F),
    val traceMuted: Color = Color(0xFF6E7885)
)

val DefaultChartColors = ChartColors()

/**
 * 瀑布色图。
 *
 * 默认 Turbo：它是 SDR 生态的事实标准（教程、旧截图都用它），换默认会让用户以为 App 坏了。
 * 代价是亮度不单调（第 0.7 段红→黄亮度反而下降），色觉障碍用户读强度会失真，
 * 所以 Viridis（亮度单调）必须在选择器里以同等地位提供，并带一行说明。
 * 由于 UI chrome 全部使用固定色、不依赖色图，选错色图不会导致功能失效。
 */
enum class ColormapStyle(val id: String, val label: String, val hintKey: String) {
    Turbo("turbo", "Turbo", "通用 · 亮度非线性"),
    Viridis("viridis", "Viridis", "亮度单调 · 色盲友好"),
    GrayScale("gray", "GrayScale", "户外强光"),
    DeepCold("deep_cold", "Deep Cold", "夜间低饱和");

    val hint: String get() = tr(hintKey)
}
