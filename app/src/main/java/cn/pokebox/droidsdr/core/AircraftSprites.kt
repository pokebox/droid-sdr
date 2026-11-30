package cn.pokebox.droidsdr.core

import android.content.Context
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize

/**
 * 机型图标图集：每类一张俯视剪影，来自 assets/aircraft_sprites.png。
 *
 * 映射表 assets/aircraft_sprites.txt 每行 `名称 x y 边长 倍率`，倍率是相对半翼展的
 * 绘制倍数（宽体画大、轻型机画小），否则 747 和塞斯纳在图上是同一个尺寸。
 *
 * 图是灰度剪影 + 透明度，绘制时用 SrcIn 染成高度色：RGB 被替换、alpha 保留，
 * 直升机那圈半透明旋翼因此自然保留成淡色桨叶，不会被涂成实心。
 */
object AircraftSprites {

    /** 一类图标：[image] 是整张图集，[src] 是这一类在图集里的位置。 */
    class Sprite(
        val image: ImageBitmap,
        val src: IntOffset,
        val size: IntSize,
        /** 绘制倍率（相对半翼展），用来区分轻重。 */
        val scale: Float
    )

    @Volatile
    private var table: Map<AircraftClass, Sprite> = emptyMap()

    private var loaded = false

    val available: Boolean get() = table.isNotEmpty()

    fun of(cls: AircraftClass?): Sprite? = if (cls == null) null else table[cls]

    fun init(ctx: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            runCatching { load(ctx) }
            loaded = true
        }
    }

    private fun load(ctx: Context) {
        val image = ctx.assets.open("aircraft_sprites.png").use {
            android.graphics.BitmapFactory.decodeStream(it)?.asImageBitmap()
        } ?: return

        val lines = ctx.assets.open("aircraft_sprites.txt").bufferedReader().use { it.readLines() }
        val out = HashMap<AircraftClass, Sprite>(16)
        for (line in lines) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            val f = t.split(' ')
            if (f.size < 5) continue
            val cls = runCatching { AircraftClass.valueOf(f[0]) }.getOrNull() ?: continue
            val x = f[1].toIntOrNull() ?: continue
            val y = f[2].toIntOrNull() ?: continue
            val size = f[3].toIntOrNull() ?: continue
            val scale = (f[4].toIntOrNull() ?: 1000) / 1000f
            out[cls] = Sprite(image, IntOffset(x, y), IntSize(size, size), scale)
        }
        table = out
    }
}
