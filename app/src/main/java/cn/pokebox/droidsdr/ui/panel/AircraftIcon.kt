package cn.pokebox.droidsdr.ui.panel

import androidx.compose.ui.graphics.Path

/**
 * 飞机图标：机头朝上（-y），[s] 是半翼展，单位与调用方坐标系一致。
 *
 * 雷达和地图共用同一份轮廓，两处的"飞机长什么样"才不会各写一套、慢慢走样。
 * 用轮廓而不是实心三角：同屏几十架时三角看起来像噪声，而"翅膀 + 尾翼"的形状
 * 一眼就能看出朝向。
 */
internal fun aircraftPath(s: Float): Path = Path().apply {
    moveTo(0f, -s * 1.15f)                  // 机头
    lineTo(s * 0.24f, -s * 0.10f)
    lineTo(s * 1.00f, s * 0.30f)            // 右翼前缘
    lineTo(s * 1.00f, s * 0.52f)            // 右翼后缘
    lineTo(s * 0.24f, s * 0.30f)
    lineTo(s * 0.22f, s * 0.72f)            // 右尾
    lineTo(s * 0.50f, s * 0.92f)
    lineTo(s * 0.50f, s * 1.02f)
    lineTo(0f, s * 0.86f)
    lineTo(-s * 0.50f, s * 1.02f)
    lineTo(-s * 0.50f, s * 0.92f)
    lineTo(-s * 0.22f, s * 0.72f)
    lineTo(-s * 0.24f, s * 0.30f)
    lineTo(-s * 1.00f, s * 0.52f)
    lineTo(-s * 1.00f, s * 0.30f)
    lineTo(-s * 0.24f, -s * 0.10f)
    close()
}
