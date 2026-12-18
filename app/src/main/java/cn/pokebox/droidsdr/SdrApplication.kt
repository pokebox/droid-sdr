package cn.pokebox.droidsdr

import android.app.Application
import android.content.res.Configuration
import cn.pokebox.droidsdr.core.AircraftDb
import cn.pokebox.droidsdr.core.AircraftSprites
import cn.pokebox.droidsdr.core.AirlineDb
import cn.pokebox.droidsdr.core.i18n.I18n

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
        // 语言必须在任何界面/通知创建之前初始化
        I18n.init(this)
        // 地图后端由源码集决定（amap / grid），各自的初始化写在自己的 MapRuntime 里
        runCatching { MapRuntime.init(this) }
        // 离线机型库（assets/aircraft.bin，由 tools/build_aircraft_db.py 生成）。
        // 放到后台线程解析：几十万条记录，主线程做会拖慢启动；解析完之前查表返回 null，
        // 界面画红点，不会出错。
        Thread {
            runCatching { AircraftDb.init(this) }
            // 机型库缺失时地图上只剩通用剪影，启动时留一条日志便于对账
            android.util.Log.i("AircraftDb", "loaded=${AircraftDb.available}")
            // 航司库（assets/airlines.bin，由 tools/build_airline_db.py 生成）也就几千条，
            // 和机型库一起在后台解析完；解析之前航司一律显示"未收录"，不会给出错的名字
            runCatching { AirlineDb.init(this) }
            android.util.Log.i("AirlineDb", "loaded=${AirlineDb.available}")
            // 机型图标图集（assets/aircraft_sprites.png）：几百 KB 的位图，也放后台，
            // 解析完之前地图退回矢量剪影，不会白屏
            runCatching { AircraftSprites.init(this) }
            android.util.Log.i("AircraftSprites", "loaded=${AircraftSprites.available}")
        }.apply { isDaemon = true; name = "aircraft-db" }.start()
    }

    /** 系统语言切换时，若处于"跟随系统"模式则立即更新界面语言。 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        I18n.onConfigurationChanged(newConfig)
    }
}
