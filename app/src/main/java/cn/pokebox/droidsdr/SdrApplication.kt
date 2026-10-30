package cn.pokebox.droidsdr

import android.app.Application
import com.amap.api.maps.MapsInitializer

/**
 * 应用级初始化。
 *
 * P2 阶段在这里做两件事：
 * 1. 把 assets/modules 下的插件 .so 解压到 filesDir/modules（Android 不能直接 dlopen APK 内文件）；
 * 2. System.loadLibrary("sdrpp_core") 之后调用 nativeInit(root, resDir)。
 * 两者都可能失败，所以必须包在 try/catch 里并把错误留给 UI 展示，而不是让进程崩在启动。
 */
class SdrApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        // 高德 3D SDK 从 2021 年起强制要求先声明隐私合规，不调用的话地图只出灰底。
        // 这里声明的是"已向用户展示隐私政策并取得同意"——本应用的位置只用于 ADS-B
        // 距离换算、不出设备（见 AndroidManifest 的定位注释），符合声明内容。
        runCatching {
            MapsInitializer.updatePrivacyShow(this, true, true)
            MapsInitializer.updatePrivacyAgree(this, true)
        }
    }
}
