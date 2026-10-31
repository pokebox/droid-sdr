package cn.pokebox.droidsdr

import android.app.Application

/**
 * 地图后端的运行时初始化。本文件属于 `src/grid` 源码集（自绘网格，无第三方地图 SDK），
 * 没有任何需要初始化的东西。
 */
internal object MapRuntime {
    fun init(app: Application) {
        // 自绘网格不依赖地图 SDK，无需初始化
    }
}
