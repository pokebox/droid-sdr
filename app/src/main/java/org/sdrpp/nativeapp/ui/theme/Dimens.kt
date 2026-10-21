package org.sdrpp.nativeapp.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 间距与尺寸 token。所有数值来自设计规范，组件里不允许再出现字面 dp。 */
@Immutable
data class SdrDimens(
    // 间距（基准 4dp）
    val spaceXxs: Dp = 2.dp,
    val spaceXs: Dp = 4.dp,
    val spaceSm: Dp = 8.dp,
    val spaceMd: Dp = 12.dp,
    val spaceLg: Dp = 16.dp,
    val spaceXl: Dp = 24.dp,
    val spaceXxl: Dp = 32.dp,
    val spaceXxxl: Dp = 48.dp,

    // 圆角
    val radiusXs: Dp = 4.dp,
    val radiusSm: Dp = 6.dp,
    val radiusMd: Dp = 8.dp,
    val radiusLg: Dp = 12.dp,
    val radiusXl: Dp = 16.dp,
    val radiusFull: Dp = 999.dp,

    // 关键尺寸
    val touchMin: Dp = 48.dp,
    val sliderTrack: Dp = 4.dp,
    val sliderThumb: Dp = 20.dp,
    val sliderThumbPressed: Dp = 24.dp,
    val sliderRowHeight: Dp = 72.dp,
    val appBarHeight: Dp = 56.dp,
    val statusBarHeight: Dp = 32.dp,
    val drawerWidth: Dp = 320.dp,
    val drawerRailWidth: Dp = 360.dp,
    val iconSm: Dp = 16.dp,
    val iconMd: Dp = 20.dp,
    val iconLg: Dp = 24.dp,
    val iconXl: Dp = 48.dp,
    val formRowHeight: Dp = 56.dp,
    val listRowHeight: Dp = 56.dp,
    val listRowTwoLine: Dp = 72.dp,
    val tableRowHeight: Dp = 32.dp,
    val buttonHeight: Dp = 40.dp,
    val segmentHeight: Dp = 36.dp,
    val rulerHeight: Dp = 24.dp,
    val pagePadding: Dp = 16.dp,
    val cardPadding: Dp = 16.dp,
    val cardGap: Dp = 12.dp,

    // 频谱区（手机竖屏）
    val spectrumFraction: Float = 0.42f,
    val vfoLineWidth: Dp = 2.dp,
    val vfoHandle: Dp = 12.dp,
    val vfoHandleSelected: Dp = 20.dp,
    val vfoTouchTarget: Dp = 32.dp,
    val fftLineWidth: Dp = 1.5.dp
)

val PhoneDimens = SdrDimens()

/** 平板：页边距、卡片内距、表单行高放大，但触控目标不缩小（手指尺寸不变）。 */
val TabletDimens = PhoneDimens.copy(
    pagePadding = 24.dp,
    cardPadding = 20.dp,
    cardGap = 16.dp,
    formRowHeight = 52.dp,
    statusBarHeight = 28.dp,
    buttonHeight = 36.dp,
    segmentHeight = 32.dp
)

/** 动效时长。拖拽类输入必须 0ms，仪器读数不能有任何滞后。 */
object Motion {
    const val Instant = 0
    const val Xs = 90
    const val Sm = 120
    const val Md = 180
    const val Lg = 240
    const val Xl = 320
}
