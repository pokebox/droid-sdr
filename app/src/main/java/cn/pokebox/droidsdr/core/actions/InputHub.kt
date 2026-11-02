package cn.pokebox.droidsdr.core.actions

/**
 * 输入分发器的全局入口。
 *
 * 分发器由 MainActivity 创建（需要 Activity 的生命周期与事件分发），而映射面板在
 * Compose 深处，两者没有父子关系。这里只做一处引用转交：写入方只有 MainActivity，
 * 读取方只有映射面板，不承担任何状态职责。
 */
object InputHub {
    @Volatile
    var dispatcher: InputDispatcher? = null
}
