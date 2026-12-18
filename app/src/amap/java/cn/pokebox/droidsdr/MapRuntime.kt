package cn.pokebox.droidsdr

import android.app.Application
import android.content.Context
import com.amap.api.maps.MapsInitializer

/**
 * 地图后端的运行时初始化。本文件属于 `src/amap` 源码集，只有启用高德时才参与编译。
 *
 * 高德 3D SDK 从 2021 年起强制要求先声明隐私合规，不调用的话地图只出灰底。
 * 这里声明的是"已向用户展示隐私政策并取得同意"——本应用的位置只用于 ADS-B
 * 距离换算、不出设备（见 AndroidManifest 的定位注释），符合声明内容。
 */
internal object MapRuntime {
    /** 高德底图由 SDK 自行管理缓存，本应用不提供地图缓存清理入口。 */
    val hasTileCache: Boolean = false

    fun tileCacheStats(ctx: Context): Pair<Long, Int> = 0L to 0

    fun clearTileCache(ctx: Context) {}

    fun init(app: Application) {
        runCatching {
            MapsInitializer.updatePrivacyShow(app, true, true)
            MapsInitializer.updatePrivacyAgree(app, true)
        }
    }
}
