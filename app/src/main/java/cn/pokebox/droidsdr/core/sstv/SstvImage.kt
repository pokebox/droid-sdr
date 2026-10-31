package cn.pokebox.droidsdr.core.sstv

/**
 * 一张 SSTV 画面（ARGB_8888 的裸数组）。
 *
 * 不用 `android.graphics.Bitmap` 是硬要求：编解码要能在 JVM 单测里跑完整往返，
 * 否则"发出去能收回来"这件事只能靠两台手机对拍，改一行代码就得重测一遍。
 * Bitmap 只在 UI 层由 [toBitmap] 一侧转换（见 SstvBitmaps.kt）。
 */
class SstvImage(
    val width: Int,
    val height: Int,
    val argb: IntArray = IntArray(width * height) { BLACK }
) {

    fun reset() {
        java.util.Arrays.fill(argb, BLACK)
    }

    fun copyFrom(src: SstvImage) {
        require(src.width == width && src.height == height)
        src.argb.copyInto(argb)
    }

    fun pixel(x: Int, y: Int): Int = argb[y * width + x]

    companion object {
        const val BLACK = 0xFF000000.toInt()

        /** 保持宽高比缩放到目标尺寸，空白补黑边（与常见 SSTV 编码器的行为一致）。 */
        fun fit(src: IntArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): SstvImage {
            val out = SstvImage(dstW, dstH)
            if (srcW <= 0 || srcH <= 0) return out

            val scale = minOf(dstW.toDouble() / srcW, dstH.toDouble() / srcH)
            val w = (srcW * scale).toInt().coerceIn(1, dstW)
            val h = (srcH * scale).toInt().coerceIn(1, dstH)
            val ox = (dstW - w) / 2
            val oy = (dstH - h) / 2

            // 双线性：源图通常远大于 320×256，nearest 会在斜边上打出锯齿，
            // 而 SSTV 本身就有 800 Hz 的带宽限制，先降采样干净一点更省事。
            for (y in 0 until h) {
                val sy = ((y + 0.5) * srcH / h - 0.5).coerceIn(0.0, (srcH - 1).toDouble())
                val y0 = sy.toInt()
                val y1 = (y0 + 1).coerceAtMost(srcH - 1)
                val fy = (sy - y0).toFloat()
                for (x in 0 until w) {
                    val sx = ((x + 0.5) * srcW / w - 0.5).coerceIn(0.0, (srcW - 1).toDouble())
                    val x0 = sx.toInt()
                    val x1 = (x0 + 1).coerceAtMost(srcW - 1)
                    val fx = (sx - x0).toFloat()
                    val c00 = src[y0 * srcW + x0]
                    val c10 = src[y0 * srcW + x1]
                    val c01 = src[y1 * srcW + x0]
                    val c11 = src[y1 * srcW + x1]
                    out.argb[(oy + y) * dstW + ox + x] = bilinear(c00, c10, c01, c11, fx, fy)
                }
            }
            return out
        }

        private fun bilinear(c00: Int, c10: Int, c01: Int, c11: Int, fx: Float, fy: Float): Int {
            var r = 0
            var g = 0
            var b = 0
            for (i in 0 until 4) {
                val c = when (i) {
                    0 -> c00; 1 -> c10; 2 -> c01; else -> c11
                }
                val wgt = when (i) {
                    0 -> (1 - fx) * (1 - fy)
                    1 -> fx * (1 - fy)
                    2 -> (1 - fx) * fy
                    else -> fx * fy
                }
                r += (((c shr 16) and 0xFF) * wgt).toInt()
                g += (((c shr 8) and 0xFF) * wgt).toInt()
                b += ((c and 0xFF) * wgt).toInt()
            }
            return (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or
                (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
        }

        // ---------------------------------------------------------------- 颜色空间
        //
        // BT.601 全范围（JFIF 用的那套）：Y 0..255，U/V 以 128 为中心。
        // SSTV 的"灰度"就是这个 Y，色度按惯例做 4:4:0 或 4:2:0 抽样。
        // 用整数运算不是为了省 CPU，是为了编解码两侧**完全对称**——
        // 浮点四舍五入两边的库不同，往返测试就会差 1 个 LSB，白白占掉容差。

        fun luma(c: Int): Int {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            return (77 * r + 150 * g + 29 * b) shr 8
        }

        fun chromaU(c: Int): Int {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            return ((-43 * r - 85 * g + 128 * b) shr 8) + 128
        }

        fun chromaV(c: Int): Int {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            return ((128 * r - 107 * g - 21 * b) shr 8) + 128
        }

        fun yuvToArgb(y: Int, u: Int, v: Int): Int {
            val yy = y.coerceIn(0, 255)
            val uu = u - 128
            val vv = v - 128
            val r = yy + ((1436 * vv) shr 10)
            val g = yy - ((352 * uu + 731 * vv) shr 10)
            val b = yy + ((1815 * uu) shr 10)
            return (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or
                (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
        }
    }
}
