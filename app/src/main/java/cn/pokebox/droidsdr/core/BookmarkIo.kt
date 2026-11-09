package cn.pokebox.droidsdr.core

import org.json.JSONObject

/**
 * 书签的 JSON 导入导出，格式：
 *
 * ```json
 * { "bookmarks": { "名称": { "frequency": 100000000.0, "bandwidth": 200000.0, "mode": 1 } } }
 * ```
 *
 * `mode` 是模式编号（0=NFM … 7=RAW），与 [DemodMode.nativeId] 相同。
 * 只写这几个字段，保证与其他 SDR 软件的导出文件互相可读。
 *
 * 解析刻意宽松：缺 bandwidth 按 0（未记录）处理，mode 越界退回 NFM，
 * 单条坏数据只跳过那一条，不影响其余条目。
 */
object BookmarkIo {

    /** 导出为 JSON。名字重复时补 ` (2)`、` (3)`，否则前一条会被后一条覆盖。 */
    fun export(list: List<Bookmark>): String {
        val root = JSONObject()
        val marks = JSONObject()
        val used = HashSet<String>()
        list.forEach { b ->
            var name = b.name.ifBlank { FreqFormat.compact(b.frequencyHz, 3) }
            if (!used.add(name)) {
                var i = 2
                while (!used.add("$name ($i)")) { i++ }
                name = "$name ($i)"
            }
            val o = JSONObject()
            o.put("frequency", b.frequencyHz.toDouble())
            o.put("bandwidth", b.bandwidthHz.toDouble())
            o.put("mode", b.mode.nativeId)
            marks.put(name, o)
        }
        root.put("bookmarks", marks)
        return root.toString(2)
    }

    /** 解析结果。`skipped` 是因为格式不对被丢掉的条目数（用于给用户一个诚实的提示）。 */
    data class Parsed(val bookmarks: List<Bookmark>, val skipped: Int)

    /**
     * 解析 JSON。id 由调用方重新分配（[startId] 起），因为文件里本来就没有 id。
     *
     * 必须含 `bookmarks` 键，缺了按空文件处理。
     */
    fun parse(text: String, startId: Long = 1L): Parsed {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return Parsed(emptyList(), 0)
        val marks = root.optJSONObject("bookmarks") ?: return Parsed(emptyList(), 0)
        val out = ArrayList<Bookmark>()
        var skipped = 0
        var id = startId
        val names = marks.keys()
        while (names.hasNext()) {
            val name = names.next()
            val o = marks.optJSONObject(name)
            if (o == null) { skipped++; continue }
            val freq = o.optDouble("frequency", Double.NaN)
            if (!freq.isFinite() || freq <= 0.0) { skipped++; continue }
            val bw = o.optDouble("bandwidth", 0.0).takeIf { it.isFinite() }?.toInt() ?: 0
            val mode = DemodMode.fromNative(o.optInt("mode", DemodMode.NFM.nativeId))
            out.add(
                Bookmark(
                    id = id++,
                    frequencyHz = freq.toLong(),
                    name = name.trim().take(40),
                    mode = mode,
                    bandwidthHz = bw.coerceAtLeast(0),
                    note = "",
                    folderId = null
                )
            )
        }
        return Parsed(out, skipped)
    }
}
