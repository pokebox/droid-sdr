package cn.pokebox.droidsdr.core

import org.json.JSONObject

/**
 * 书签的 JSON 导入导出，格式与 SDR++ `frequency_manager` 一致：
 *
 * ```json
 * { "bookmarks": { "名称": { "frequency": 100000000.0, "bandwidth": 200000.0, "mode": 1 } } }
 * ```
 *
 * `mode` 是 SDR++ `RADIO_IFACE_MODE_*` 的编号（0=NFM … 7=RAW），与 [DemodMode.nativeId] 相同。
 * 上游导出时也不写别的字段，所以这里不做扩展——互相能读比"信息更全"重要。
 *
 * 解析刻意宽松：缺 bandwidth 按 0（未记录）处理，mode 越界退回 NFM，
 * 单条坏数据只跳过那一条。上游导入是"逐条 try 捕获"的，这里保持同样的容错级别。
 */
object BookmarkIo {

    /** 导出为上游可读的 JSON。名字重复时补 ` (2)`、` (3)`，否则前一条会被后一条覆盖。 */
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
     * 解析上游格式。id 由调用方重新分配（[startId] 起），因为 JSON 里本来就没有 id。
     *
     * 必须含 `bookmarks` 键——上游也是这么校验的（缺了直接报 "File does not contains any bookmarks"）。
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
