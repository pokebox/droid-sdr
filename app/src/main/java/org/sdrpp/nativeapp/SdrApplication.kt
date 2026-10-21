package org.sdrpp.nativeapp

import android.app.Application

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
    }
}
