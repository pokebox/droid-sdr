package cn.pokebox.droidsdr.core

/**
 * 书签与书签文件夹的文本编解码。
 *
 * 一行一条、字段用 `\u0001` 分隔（与 `vfos` 快照同一套约定），不引 JSON 依赖：
 * SharedPreferences 里存字符串，解析失败只丢一行，不会把整份数据读废。
 *
 * **向后兼容是硬约束**：老版本的 [Bookmark] 只有 4 个字段（id / 频率 / 名字 / 模式），
 * 那时"名字"存的是自动生成的频率串。升级后字段变成 6 个，旧数据必须照样读得出来，
 * 而且要把那个自动频率串识别成"没有标题"——否则用户的书签列表会突然全变成
 * `433.920 MHz` 这种看起来像 bug 的标题。
 *
 * 编成纯函数（不碰 Context / SharedPreferences）是为了能在 JVM 单测里逐条断言：
 * 这段代码出错的表现是"书签悄悄少了几条"，在设备上很难发现。
 */
object BookmarkCodec {

    private const val SEP = '\u0001'

    /** 老版本自动生成的名字形如 `433.920 MHz`，用它判断"这其实是没标题"。 */
    private fun looksAutoName(name: String, hz: Long): Boolean =
        name == FreqFormat.compact(hz, 3)

    /**
     * 编码：`id\1freqHz\1name\1mode\1note\1folderId\1bandwidthHz\1`（尾部留一个空串占位）。
     *
     * 尾部那个分隔符不是多余的：以后再加字段时，老代码读到的列数不会变，
     * 也就不会把"新增的空字段"误判成第 7 列有值。
     */
    fun encode(list: List<Bookmark>): String =
        list.joinToString("\n") { b ->
            "${b.id}$SEP${b.frequencyHz}$SEP${b.name}$SEP${b.mode.id}" +
                "$SEP${b.note}$SEP${b.folderId.orEmpty()}$SEP${b.bandwidthHz}$SEP"
        }

    fun decode(text: String): List<Bookmark> =
        text.lineSequence().mapNotNull { decodeLine(it) }.toList()

    /** 解析一行；脏数据返回 null（不抛异常，一条坏数据不该拖垮整个列表）。 */
    fun decodeLine(line: String): Bookmark? {
        if (line.isBlank()) return null
        val p = line.split(SEP)
        // 4 列是历史最短格式；再少就是脏数据
        if (p.size < 4) return null
        val id = p[0].toLongOrNull() ?: return null
        val hz = p[1].toLongOrNull() ?: return null
        val mode = DemodMode.fromId(p[3])
        // 5/6 列的旧格式：缺的字段补默认值
        val note = p.getOrNull(4).orEmpty()
        val folderId = p.getOrNull(5)?.trim()?.takeIf { it.isNotEmpty() }
        // 第 7 列是后加的带宽。旧格式这一列是尾部占位空串，toIntOrNull 得到 null → 0（未记录）
        val bandwidth = p.getOrNull(6)?.toIntOrNull() ?: 0
        val rawName = p[2]
        // 迁移：旧的自动频率串当作空标题（空标题在界面上按频率显示，视觉等价但可编辑）
        val name = if (looksAutoName(rawName, hz)) "" else rawName
        return Bookmark(
            id = id,
            frequencyHz = hz,
            name = name,
            mode = mode,
            bandwidthHz = bandwidth,
            note = note,
            folderId = folderId
        )
    }

    /** 文件夹：一行一条 `id\1name`。 */
    fun encodeFolders(list: List<BookmarkFolder>): String =
        list.joinToString("\n") { "${it.id}$SEP${it.name}" }

    fun decodeFolders(text: String): List<BookmarkFolder> =
        text.lineSequence().mapNotNull { line ->
            if (line.isBlank()) return@mapNotNull null
            val p = line.split(SEP)
            if (p.size < 2) return@mapNotNull null
            val id = p[0].trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            BookmarkFolder(id, p[1])
        }.toList()
}
