package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 格式化层的纯 JVM 测试（不需要 Android 运行时，也不需要设备）。
 *
 * 这些断言盯的是两类"静默错误"——它们不会让编译失败、截图上也看不出异常，
 * 只会在用户手里表现为"读数不对"或"滑一档没反应"：
 * 1. 读数分辨率被显示层抹平（8600 与 8650 显示成同一个数）；
 * 2. 负号被编辑器/字体换成 ASCII '-'（U+2212 与 '-' 肉眼几乎一样，但排版宽度不同）。
 */
class FreqFormatTest {

    /** 折叠头摘要用的短格式，k 缩写只在摘要里出现。 */
    @Test
    fun trimLabelValue_usesHzIntegerSoEveryStepIsVisible() {
        // 函数层：不含单位，单位由调用处拼 " Hz"
        assertEquals("+8 650", FreqFormat.trimLabelValue(8650))
        assertEquals("+8 600", FreqFormat.trimLabelValue(8600))
        assertEquals("\u22121 250", FreqFormat.trimLabelValue(-1250))
        assertEquals("0", FreqFormat.trimLabelValue(0))
        assertEquals("\u221215 000", FreqFormat.trimLabelValue(-15000))
        assertEquals("+50", FreqFormat.trimLabelValue(50))
        assertEquals("\u221250", FreqFormat.trimLabelValue(-50))
        assertEquals("+999", FreqFormat.trimLabelValue(999))
    }

    /** 显示层：调用处拼单位后的完整串，5 个样例逐项核对。 */
    @Test
    fun trimLabelValue_displayStringWithUnit() {
        assertEquals("+8 650 Hz", FreqFormat.trimLabelValue(8650) + " Hz")
        assertEquals("+8 600 Hz", FreqFormat.trimLabelValue(8600) + " Hz")
        assertEquals("\u22121 250 Hz", FreqFormat.trimLabelValue(-1250) + " Hz")
        assertEquals("0 Hz", FreqFormat.trimLabelValue(0) + " Hz")
        assertEquals("\u221215 000 Hz", FreqFormat.trimLabelValue(-15000) + " Hz")
    }

    /**
     * 负号必须是 U+2212，不能是 ASCII '-'。
     *
     * 这条是唯一能抓住"负号被悄悄替换"的断言：如果源码与期望值同时被换成 ASCII '-'，
     * 上面的 assertEquals 会**恒通过**，而这四轮要防的恰恰是这件事。
     * 顺带用两个码位长度比较，避免肉眼把两者看成同一个字符。
     */
    @Test
    fun trimLabelValue_negativeSignIsRealMinusNotAsciiHyphen() {
        val s = FreqFormat.trimLabelValue(-1250)
        assertNotEquals('-', s[0])
        assertEquals('\u2212', s[0])
        // "−1 250" 是 6 个码位：'−' + '1' + ' ' + '2' + '5' + '0'
        // （写错这个数会把正确实现判成失败，所以按实际输出核过一遍再写）
        assertEquals(6, s.length)
        // 相邻两档 50 Hz 必须产生不同字符串（这就是"滑一档读数不变"的根因检查）
        assertNotEquals(FreqFormat.trimLabelValue(8600), FreqFormat.trimLabelValue(8650))
    }

    /** 带宽：最多一位小数；整 kHz 不带 ".0"；<1 kHz 用 Hz。 */
    @Test
    fun bandwidth_neverShowsMoreThanOneDecimal() {
        assertEquals("200 Hz", FreqFormat.bandwidth(200))
        assertEquals("2.8 kHz", FreqFormat.bandwidth(2800))
        assertEquals("12.5 kHz", FreqFormat.bandwidth(12500))
        assertEquals("48 kHz", FreqFormat.bandwidth(48000))
        assertEquals("150 kHz", FreqFormat.bandwidth(150000))
        assertEquals("250 kHz", FreqFormat.bandwidth(250000))
        // 整值不许出现 "12.0 kHz" 这种带小数的写法
        assertNotEquals("48.0 kHz", FreqFormat.bandwidth(48000))
        // 任何输出都不许出现两位以上小数
        listOf(200, 2800, 12500, 48000, 150000, 250000).forEach {
            val s = FreqFormat.bandwidth(it)
            val dot = s.indexOf('.')
            if (dot >= 0) {
                val decimals = s.substring(dot + 1).takeWhile { ch -> ch.isDigit() }
                assertTrue("带宽 $it 出现 ${decimals.length} 位小数：$s", decimals.length <= 1)
            }
        }
    }

    /**
     * 折叠头摘要的宽度上限。
     *
     * 不能用"≤20 字符"这种计数口径：20 个纯中文字 ≈ 240dp，而摘要可用宽只有约 213dp
     * （折叠头内容 305 − 标题 `发射参数` 4×14=56 − 点 6 − 间隔 6 − 箭头前 8 − 箭头 16），
     * 溢出会被 `…` 吃掉，而字符数断言**照样通过** —— 又是一个假通过。
     * 所以按宽度算：12sp 下 全角≈12dp、半角≈7.2dp。
     */
    private fun summaryWidthDp(s: String): Double =
        s.sumOf { ch ->
            val code = ch.code
            // CJK / 全角标点 / 全角空格按 12dp，其余（ASCII、U+2212、空格）按 7.2dp
            if (code > 0x2E7F) 12.0 else 7.2
        }

    @Test
    fun collapsibleSummary_fitsInOneLineAtPhoneWidth() {
        // 摘要区可用宽 = 305（折叠头内容）− 标题宽 − 点 6 − 间隔 6 − 箭头前 8 − 箭头 16
        //               = 269 − 标题宽（14sp 全角 14dp/字）
        val availableForTx = 213.0      // 标题「发射参数」4 字 = 56dp
        val availableForSquelch = 241.0 // 标题「静噪」2 字 = 28dp
        // 最长真实组合：亚音 250.3 Hz · 100%（摘要里最宽的一档）
        assertTrue(
            "摘要过宽：${summaryWidthDp("亚音 250.3 Hz · 100%")}dp",
            summaryWidthDp("亚音 250.3 Hz · 100%") <= availableForTx
        )
        // 刚修好的"完全没偏离"分支：85% · 20 dB
        assertTrue(
            "摘要过宽：${summaryWidthDp("85% · 20 dB")}dp",
            summaryWidthDp("85% · 20 dB") <= availableForTx
        )
        // 静噪摘要：射频 −120.0 dB · 音频 −120.0 dB（标题只有 2 字，可用宽最小）
        //
        // 这里用的是**最坏合法值**（门限下限 -120.0），不是某一时刻的快照值
        // （-95.0 / -70.0 这类）。快照值只证明"这一刻安全"：门限一变、串变长，
        // 断言照样绿，而界面已经开始省略。最坏值证明的是"所有合法取值都安全"——
        // 断言要守的是性质，不是快照。
        // 算式：每段 射频(2CJK=24) + 7.2 + −120.0(6×7.2=43.2) + 7.2 + dB(14.4) = 96.0dp
        //       两段 192.0 + " · " 21.6 = 213.6dp ≤ 241dp
        val worstSquelchSummary = "射频 −120.0 dB · 音频 −120.0 dB"
        assertTrue(
            "静噪摘要（最坏值）过宽：${summaryWidthDp(worstSquelchSummary)}dp",
            summaryWidthDp(worstSquelchSummary) <= availableForSquelch
        )
    }

    /**
     * 书签与提示语里的频率必须带单位，且按量级切换 kHz / MHz / GHz。
     *
     * 只写 `439.600` 时，短波 `7.074` 和对讲 `439.600` 在同一个列表里无法区分
     * ——用户得先知道自己在哪个频段才能读。三条边界（1 MHz / 1 GHz）各验一次，
     * 因为跨量级的分支写错只会表现为"单位不对"，不会崩。
     */
    @Test
    fun withUnit_switchesUnitByMagnitude() {
        // kHz 段：尾零去掉，保留 100 Hz 精度
        assertEquals("530 kHz", FreqFormat.withUnit(530_000))
        assertEquals("100.8 kHz", FreqFormat.withUnit(100_800))
        // MHz 段：固定 3 位小数（仪表读数习惯，与顶部大读数一致）
        assertEquals("1.008 MHz", FreqFormat.withUnit(1_008_000))
        assertEquals("7.074 MHz", FreqFormat.withUnit(7_074_000))
        assertEquals("145.500 MHz", FreqFormat.withUnit(145_500_000))
        assertEquals("433.920 MHz", FreqFormat.withUnit(433_920_000))
        // GHz 段
        assertEquals("1.090 GHz", FreqFormat.withUnit(1_090_000_000))
        // 边界：恰好 1 MHz 进 MHz 段，恰好 1 GHz 进 GHz 段，不能落到下一档
        assertEquals("1.000 MHz", FreqFormat.withUnit(1_000_000))
        assertEquals("1.000 GHz", FreqFormat.withUnit(1_000_000_000))
    }

    /**
     * 编辑框初始文本：只保留有效位，去掉小数末尾的 0。
     *
     * 读数用 6 位小数是为了对齐和看 Hz 级变化，但编辑时必须去掉——
     * 否则用户每次改频率都要先删一串 0。整数频率连小数点一起省掉。
     */
    @Test
    fun editText_dropsTrailingZeros() {
        assertEquals("107.51", FreqFormat.editText(107_510_000))
        assertEquals("107.5", FreqFormat.editText(107_500_000))
        assertEquals("145", FreqFormat.editText(145_000_000))      // 整 MHz：不留小数点
        assertEquals("100", FreqFormat.editText(100_000_000))
        assertEquals("0.5265", FreqFormat.editText(526_500))       // 中波
        assertEquals("433.92", FreqFormat.editText(433_920_000))
        assertEquals("7.074", FreqFormat.editText(7_074_000))
        // 解析回来必须与原始频率一致：去掉的只能是值为 0 的位
        assertEquals(107_510_000L, FreqFormat.editText(107_510_000).toDouble().let { (it * 1e6).toLong() })
    }
}
