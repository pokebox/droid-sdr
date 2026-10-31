package cn.pokebox.droidsdr

import android.app.Application
import cn.pokebox.droidsdr.core.AircraftDb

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
        // 地图后端由源码集决定（amap / grid），各自的初始化写在自己的 MapRuntime 里
        runCatching { MapRuntime.init(this) }
        // 离线机型库（assets/aircraft.bin，由 tools/build_aircraft_db.py 生成）。
        // 放到后台线程解析：几十万条记录，主线程做会拖慢启动；解析完之前查表返回 null，
        // 界面画红点，不会出错。
        Thread {
            runCatching { AircraftDb.init(this) }
            // 机型库缺失时所有飞机都会画红点，启动时留一条日志便于对账
            android.util.Log.i("AircraftDb", "loaded=${AircraftDb.available}")
        }.apply { isDaemon = true; name = "aircraft-db" }.start()
    }
}
