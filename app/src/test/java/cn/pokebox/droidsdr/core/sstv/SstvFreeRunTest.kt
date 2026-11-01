package cn.pokebox.droidsdr.core.sstv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "持续解码 + 自动识别模式"的测试。
 *
 * 这两件事是同一个需求的两面：robot36 那类解码器的做法是——不等 VIS，
 * 按当前模式一直解，同时用**相邻同步脉冲的间隔**反推行长度来纠正模式。
 * 所以这里的用例都在验证"没有 VIS 也能解"和"间隔能对上号"。
 */
class SstvFreeRunTest {

    private companion object {
        const val RATE = 48_000

        /** VIS 头总长：300 引导 + 10 间隔 + 300 引导 + 10 位 × 30 ms = 910 ms。 */
        const val VIS_SAMPLES = 910 * RATE / 1000
    }

    private fun pattern(w: Int, h: Int): SstvImage {
        val img = SstvImage(w, h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val r = x * 255 / (w - 1)
                val g = y * 255 / (h - 1)
                val b = if (((x / 16) + (y / 16)) % 2 == 0) 255 else 0
                img.argb[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return img
    }

    /** 编码 → 丢掉前 [skip] 个样本 → 喂 [limit] 个给解码器。 */
    private fun feed(
        enc: SstvEncoder,
        dec: SstvDecoder,
        skip: Int = 0,
        limit: Int = Int.MAX_VALUE
    ) {
        val buf = FloatArray(4096)
        var skipped = 0
        var fed = 0
        while (fed < limit) {
            val n = enc.read(buf, buf.size)
            if (n <= 0) break
            var off = 0
            if (skipped < skip) {
                val s = minOf(n, skip - skipped)
                skipped += s
                off = s
            }
            if (off >= n) continue
            val take = minOf(n - off, limit - fed)
            dec.feed(buf, off, take)
            fed += take
        }
    }

    private fun meanLuma(img: SstvImage, rows: Int): Double {
        var sum = 0L
        var n = 0
        val h = rows.coerceAtMost(img.height)
        for (y in 0 until h) {
            for (x in 0 until img.width) {
                sum += SstvImage.luma(img.argb[y * img.width + x])
                n++
            }
        }
        return if (n == 0) 0.0 else sum.toDouble() / n
    }

    /**
     * 没有任何信号时不能往画面里画东西。
     *
     * 自由解码从第一个样本起就在找同步，麦克风底噪里随机的 1200 Hz 抖动一样满足
     * "脉冲宽度"这一条——没这道锁的时候实测 3 秒刷出 27 行彩色噪点。
     */
    @Test
    fun freeRunIgnoresNoiseWhenNoSignal() {
        val m = SstvMode.MARTIN_M1
        val dec = SstvDecoder(RATE).apply {
            configure(freeRun = true, autoDetect = false, fallback = m)
        }
        // 固定种子的伪随机噪声，跑起来每次一样
        var seed = 12345L
        val noise = FloatArray(4096)
        var fed = 0
        while (fed < 5 * RATE) {
            for (i in noise.indices) {
                seed = seed * 6364136223846793005L + 1442695040888963407L
                noise[i] = ((seed shr 40).toInt() and 0xFFFF) / 32768f - 1f
            }
            dec.feed(noise, noise.size)
            fed += noise.size
        }
        assertEquals("底噪被当成同步脉冲画了出来", 0, dec.rowsDone)
        assertEquals("画面不该被写入", 0.0, meanLuma(dec.image!!, m.height), 0.0)
    }

    /**
     * 砍掉 VIS 头（并且从一行的中间开始听），freeRun 仍然能把后面的行解出来。
     *
     * 这就是用户说的"就算错过前导码也可以继续解码出后面的内容"。
     */
    @Test
    fun freeRunDecodesWithoutVis() {
        val m = SstvMode.ROBOT_36
        val src = pattern(m.width, m.height)
        // 关掉自动识别，单独验证"按指定模式硬解"这一条
        val dec = SstvDecoder(RATE).apply {
            configure(freeRun = true, autoDetect = false, fallback = m)
        }
        assertEquals("freeRun 应当立刻起一张图", m.id, dec.mode?.id)
        assertTrue("这不是 VIS 确认的", !dec.modeConfirmed)

        // 910 ms 的 VIS 之后再过 90 ms —— 落在第一行中间
        feed(SstvEncoder(m, src, RATE), dec, skip = VIS_SAMPLES + 90 * RATE / 1000,
            limit = 15 * RATE)

        assertEquals(m.id, dec.mode?.id)
        assertTrue("只解出 ${dec.rowsDone} 行", dec.rowsDone > 80)
        val mean = meanLuma(dec.image!!, dec.rowsDone)
        println("Robot 36 无 VIS 解出 ${dec.rowsDone} 行，平均亮度 ${"%.1f".format(mean)}")
        assertTrue("解出来是黑屏（平均亮度 $mean）", mean > 60.0)
    }

    /**
     * 同步间隔能反推出模式：故意把 fallback 猜成 Martin M1，看它能不能自己改判。
     *
     * 这几个模式横跨 150~500 ms 的行长，且猜的那个（Martin M1，同步宽 4.86 ms）
     * 与其中几个（Robot 36/72、Scottie 的 9 ms，PD 的 20 ms）同步宽度都不一样——
     * 顺带验证"猜错模式时同步宽度窗口不能把真信号挡在门外"。
     */
    @Test
    fun autoDetectIdentifiesModeFromLineInterval() {
        val cases = listOf(
            SstvMode.ROBOT_36,
            SstvMode.ROBOT_72,
            SstvMode.MARTIN_M2,
            SstvMode.SCOTTIE_S2,
            SstvMode.PD_50
        )
        for (m in cases) {
            val dec = SstvDecoder(RATE).apply {
                configure(freeRun = true, autoDetect = true, fallback = SstvMode.MARTIN_M1)
            }
            feed(
                SstvEncoder(m, SstvImage(m.width, m.height), RATE), dec,
                skip = VIS_SAMPLES, limit = 9 * RATE
            )
            assertEquals("按行间隔没认出 ${m.label}", m.id, dec.mode?.id)
            assertTrue("${m.label} 不该被当成 VIS 确认", !dec.modeConfirmed)
        }
    }

    /**
     * 收到真 VIS 时以 VIS 为准：持续解码只是"猜"，前导码才是权威。
     */
    @Test
    fun visOverridesGuessInFreeRun() {
        val m = SstvMode.MARTIN_M1
        val dec = SstvDecoder(RATE).apply {
            configure(freeRun = true, autoDetect = true, fallback = SstvMode.ROBOT_36)
        }
        assertEquals(SstvMode.ROBOT_36.id, dec.mode?.id)

        feed(SstvEncoder(m, pattern(m.width, m.height), RATE), dec, limit = 12 * RATE)

        assertEquals("VIS 没把猜错的模式纠正过来", m.id, dec.mode?.id)
        assertTrue("模式应当被标记为 VIS 确认", dec.modeConfirmed)
        assertTrue("只解出 ${dec.rowsDone} 行", dec.rowsDone > 15)
    }

    /**
     * 只开"自动认识"、关掉"持续解码"：不硬解，等认出模式再开画。
     *
     * 这是两个开关拆开之后最有用的组合——不会出现"按错的模式先画一堆噪点"。
     */
    @Test
    fun autoDetectAloneAcquiresWithoutVis() {
        val m = SstvMode.ROBOT_36
        val dec = SstvDecoder(RATE).apply {
            configure(freeRun = false, autoDetect = true, fallback = SstvMode.MARTIN_M1)
        }
        assertEquals("不该凭空起一张图", null, dec.mode)

        feed(
            SstvEncoder(m, pattern(m.width, m.height), RATE), dec,
            skip = VIS_SAMPLES, limit = 12 * RATE
        )

        assertEquals("自动识别没认出 ${m.label}", m.id, dec.mode?.id)
        assertTrue("认出来之后应当开画，只解出 ${dec.rowsDone} 行", dec.rowsDone > 20)
    }

    /**
     * 用户报的那个 bug：Scottie DX 被判成 PD 90。
     *
     * 行长度差着 33%，本来不该混；一个假同步把 1050 ms 切成 ~700 ms 就会混。
     * 现在靠同步宽度（9 ms vs 20 ms）先分档，再从档内比间隔。
     */
    @Test
    fun scottieDxIsNotMisdetectedAsPd90() {
        val m = SstvMode.SCOTTIE_DX
        // 故意把起步猜测设成 PD 90，复现用户当时的处境
        val dec = SstvDecoder(RATE).apply {
            configure(freeRun = true, autoDetect = true, fallback = SstvMode.PD_90)
        }
        // Scottie DX 一行 1050 ms，20 秒只有 19 行，够估计器出手
        feed(
            SstvEncoder(m, SstvImage(m.width, m.height), RATE), dec,
            skip = VIS_SAMPLES, limit = 20 * RATE
        )
        assertEquals("Scottie DX 又被判成了 ${dec.mode?.label}", m.id, dec.mode?.id)
    }

    /**
     * 行中间冒出一个假同步（深色块被扬声器失真压到 1200 Hz 附近）时：
     * 必须把它丢掉，不能让 1050 ms 的一行被切成 700 ms。
     *
     * 这条抄的是 robot36 的 `if (hpos < minimum_length)`——早于 0.95×行长的同步
     * 一律不认。没有这一条，Scottie DX 就会被判成 PD 90（用户报的那个 bug）。
     */
    @Test
    fun spuriousMidLineSyncIsIgnored() {
        val m = SstvMode.SCOTTIE_DX
        val total = 14 * RATE
        val audio = FloatArray(total)
        val enc = SstvEncoder(m, SstvImage(m.width, m.height), RATE)
        val chunk = FloatArray(4096)
        var off = 0
        while (off < total) {
            val n = enc.read(chunk, minOf(chunk.size, total - off))
            if (n <= 0) break
            System.arraycopy(chunk, 0, audio, off, n)
            off += n
        }

        // 从第 6 行起，在每行 700 ms 处插 9 ms 的 1200 Hz（宽度正好落在 9 ms 档）
        val lineSamples = (m.lineMs * RATE / 1000.0).toInt()
        val burst = (9.0 * RATE / 1000.0).toInt()
        var line = 6
        while (true) {
            val at = VIS_SAMPLES + line * lineSamples + (700.0 * RATE / 1000.0).toInt()
            if (at + burst >= total) break
            for (i in 0 until burst) {
                audio[at + i] = (0.6 * kotlin.math.sin(2.0 * Math.PI * 1200.0 * i / RATE)).toFloat()
            }
            line++
        }

        val dec = SstvDecoder(RATE).apply {
            configure(freeRun = true, autoDetect = true, fallback = SstvMode.PD_90)
        }
        dec.feed(audio, VIS_SAMPLES, total - VIS_SAMPLES)

        assertEquals("假同步让它改判成了 ${dec.mode?.label}", m.id, dec.mode?.id)
        // 13.1 秒的 Scottie DX 一共 12 行多一点。假同步如果被当成一行的起点，
        // 行数会翻到 20 以上——上界盯的就是这个。
        println("Scottie DX 注入假同步后解出 ${dec.rowsDone} 行")
        assertTrue("行数异常（假同步被当成一行？）：${dec.rowsDone}", dec.rowsDone in 5..13)
    }

    /**
     * 上一幅只收了一半，接着来了一幅**更长行**的新图（Scottie DX → Robot 36）。
     *
     * 这是用户实际碰到的死局：新同步全部早于旧行长的 0.85 倍，被一个个丢掉，
     * 自动识别收不到脉冲，图像就一直卡在旧的那一幅上，只能重启 App。
     */
    @Test
    fun partialFrameSwitchesToFasterNewMode() {
        val slow = SstvMode.SCOTTIE_DX
        val fast = SstvMode.ROBOT_36
        val dec = SstvDecoder(RATE).apply {
            configure(freeRun = true, autoDetect = true, fallback = slow)
        }
        // 先收 7 秒 DX（约 5 行，半截）
        feed(SstvEncoder(slow, pattern(slow.width, slow.height), RATE), dec,
            skip = VIS_SAMPLES, limit = 7 * RATE)
        assertTrue("半截图应该有内容：${dec.rowsDone}", dec.rowsDone in 1..slow.height)

        // 换成 Robot 36 再来一段
        feed(SstvEncoder(fast, pattern(fast.width, fast.height), RATE), dec,
            skip = VIS_SAMPLES, limit = 10 * RATE)

        assertEquals("没切到新模式，还卡在 ${dec.mode?.label}", fast.id, dec.mode?.id)
        assertTrue("新一幅应当已经开画：${dec.rowsDone}", dec.rowsDone > 10)
    }

    /**
     * **断流不能丢图**：接收弱信号（比如空间站）时，中间掉几秒是常态。
     *
     * 早先写了个"静默 3 秒就当这一幅结束"的判定，那对弱信号是灾难——
     * 掉一次就重开一张，永远收不满。这里明确锁死行为：断流照收，
     * 回来接着往同一张图上补。
     */
    @Test
    fun partialFrameSurvivesDropouts() {
        val m = SstvMode.ROBOT_36
        val starts = ArrayList<SstvMode>()
        val dec = SstvDecoder(RATE, object : SstvDecoder.Listener {
            override fun onMode(mode: SstvMode, image: SstvImage) { starts += mode }
        }).apply { configure(freeRun = true, autoDetect = true, fallback = m) }

        val src = pattern(m.width, m.height)
        feed(SstvEncoder(m, src, RATE), dec, limit = 8 * RATE)   // 约 50 行
        val firstRows = dec.rowsDone
        assertTrue("第一段应该收到一些行：$firstRows", firstRows > 20)

        // 4 秒静音：信号掉了
        val before = starts.size
        val silence = FloatArray(4 * RATE)
        dec.feed(silence, silence.size)
        assertEquals("断流期间不该重开画面", before, starts.size)

        // 信号回来，同一幅图继续
        feed(SstvEncoder(m, src, RATE), dec, skip = 8 * RATE, limit = 6 * RATE)

        assertEquals("断流后不该重开新的一幅", before, starts.size)
        assertTrue(
            "断流后没有接着补：$firstRows → ${dec.rowsDone}",
            dec.rowsDone > firstRows + 20
        )
        assertEquals(m.id, dec.mode?.id)
    }

    /**
     * 瀑布模式（持续解码开）：每解一行就回调一次，永不触发"收完"。
     *
     * 这是 robot36 的显示方式——一行一行往上滚，没有帧边界。
     */
    @Test
    fun rollModeEmitsEveryLineAndNeverCompletes() {
        val m = SstvMode.ROBOT_36
        val lines = ArrayList<Int>()
        var completes = 0
        var starts = 0
        val dec = SstvDecoder(RATE, object : SstvDecoder.Listener {
            override fun onMode(mode: SstvMode, image: SstvImage) { starts++ }
            override fun onComplete(mode: SstvMode, image: SstvImage) { completes++ }
            override fun onLine(mode: SstvMode, image: SstvImage, row: Int) { lines += row }
        }).apply {
            configure(freeRun = true, autoDetect = true, fallback = m, roll = true)
        }

        // 3 秒：VIS 910 ms 之后约 14 行
        feed(SstvEncoder(m, pattern(m.width, m.height), RATE), dec, limit = 3 * RATE)

        assertTrue("瀑布模式没有逐行回调：${lines.size}", lines.size >= 10)
        assertEquals("瀑布模式不该报收完", 0, completes)
        // 开局会有两次 onMode：configure 先按选定模式开一张，
        // 估计器锁定后再确认一次（都是空的，看不到差别）。之后不该再重开。
        assertTrue("画面被反复重开：$starts", starts <= 2)
        // 行号必须是 0,1,2... 递增（显示层按它滚动）
        assertEquals((0 until lines.size).toList(), lines)
        assertTrue("进度应停在满格附近：${dec.rowsDone}", dec.rowsDone <= m.height)
    }

    /**
     * 瀑布模式：**信号断了也要继续滚**（robot36 的行为）。
     *
     * 没有同步脉冲时按估计行长继续推进，解出来是噪声行——画面不会停。
     */
    @Test
    fun rollModeKeepsScrollingWithoutSignal() {
        val m = SstvMode.ROBOT_36
        var lines = 0
        val dec = SstvDecoder(RATE, object : SstvDecoder.Listener {
            override fun onLine(mode: SstvMode, image: SstvImage, row: Int) { lines++ }
        }).apply { configure(freeRun = true, autoDetect = true, fallback = m, roll = true) }

        // 先给 2 秒真信号，再给 3 秒纯噪声（没有同步）
        feed(SstvEncoder(m, pattern(m.width, m.height), RATE), dec, limit = 2 * RATE)
        val afterSignal = lines
        assertTrue("真信号阶段应该在滚：$afterSignal", afterSignal >= 6)

        val rnd = java.util.Random(7)
        val noise = FloatArray(3 * RATE) { (rnd.nextGaussian() * 0.2).toFloat() }
        dec.feed(noise, noise.size)

        assertTrue(
            "断信号后瀑布停了：$afterSignal → $lines",
            lines > afterSignal + 10
        )
    }

    /**
     * 瀑布模式下换模式不清屏：画面继续往上顶。
     */
    @Test
    fun rollModeKeepsScreenWhenModeChanges() {
        // 用两个**同尺寸**的模式：几何一变本来就得重建缓冲（物理限制），
        // 这条用例管的是"同尺寸换编码不许清屏"。
        val a = SstvMode.MARTIN_M1
        val b = SstvMode.SCOTTIE_S1
        var resets = 0
        val dec = SstvDecoder(RATE, object : SstvDecoder.Listener {
            override fun onMode(mode: SstvMode, image: SstvImage) {
                // 尺寸变化才重建；同尺寸视为"不清屏"
                if (image.width != mode.width || image.height != mode.height) resets++
            }
        }).apply { configure(freeRun = true, autoDetect = true, fallback = a, roll = true) }

        feed(SstvEncoder(a, pattern(a.width, a.height), RATE), dec, limit = 2 * RATE)
        val imgBefore = dec.image
        dec.beginImage(b, true)
        assertSame("换模式后画面对象被换掉了（会清屏）", imgBefore, dec.image)
    }

    /**
     * 监听途中切换瀑布开关必须立刻生效（原来按了没反应）。
     *
     * 现在是"两种模式都滚"，区别只在解满之后：瀑布回绕继续，整幅停住等下一幅。
     * 所以判据换成"关掉后行游标归零、重新从第 0 行往上顶"。
     */
    @Test
    fun rollToggleTakesEffectWhileRunning() {
        val m = SstvMode.ROBOT_36
        var lines = 0
        val rows = ArrayList<Int>()
        val dec = SstvDecoder(RATE, object : SstvDecoder.Listener {
            override fun onLine(mode: SstvMode, image: SstvImage, row: Int) { lines++; rows += row }
        })
        dec.configure(freeRun = true, autoDetect = true, fallback = m, roll = false)
        feed(SstvEncoder(m, pattern(m.width, m.height), RATE), dec, limit = 2 * RATE)
        assertTrue("整幅模式也该从下往上出图：$lines", lines > 5)
        val beforeRoll = dec.rowsDone

        // 中途打开瀑布：继续往上顶
        dec.setRoll(true)
        feed(SstvEncoder(m, pattern(m.width, m.height), RATE), dec, limit = 2 * RATE)
        assertTrue("打开瀑布后没继续出图", lines > beforeRoll + 5)

        // 再关掉：回到整幅，游标归零重新刷
        dec.setRoll(false)
        assertEquals("关掉瀑布后行游标应归零", 0, dec.rowsDone)
        val rowsAtOff = rows.size
        feed(SstvEncoder(m, pattern(m.width, m.height), RATE), dec, limit = 2 * RATE)
        assertTrue("关掉后应该重新开始出图", rows.size > rowsAtOff)
        assertEquals("重新刷要从第 0 行开始", 0, rows[rowsAtOff])
    }

    /**
     * 瀑布的滚速要稳：带噪声时行数不能明显偏离标称。
     *
     * 原实现在每个同步上把游标硬跳过去，丢一个同步再补回来就会顿一下，
     * 肉眼是"时快时慢"。
     */
    @Test
    fun rollCadenceStaysSteadyUnderNoise() {
        val m = SstvMode.ROBOT_36
        var lines = 0
        val dec = SstvDecoder(RATE, object : SstvDecoder.Listener {
            override fun onLine(mode: SstvMode, image: SstvImage, row: Int) { lines++ }
        }).apply { configure(freeRun = true, autoDetect = true, fallback = m, roll = true) }

        val rnd = java.util.Random(3)
        val src = SstvEncoder(m, pattern(m.width, m.height), RATE)
        val buf = FloatArray(4096)
        var fed = 0
        while (fed < 5 * RATE) {
            val n = src.read(buf, buf.size)
            if (n <= 0) break
            for (i in 0 until n) buf[i] += (rnd.nextGaussian() * 0.06).toFloat()
            dec.feed(buf, n)
            fed += n
        }
        // 5 秒：VIS 910 ms 之后约 27 行
        assertTrue("行数偏离太多（滚速不稳）：$lines", lines in 22..33)
    }

    /**
     * 用户实测场景：RGB（Scottie S2）发完改发 YUV（PD 50）。
     *
     * 两条都必须成立：自动识别要改判，改判之后**瀑布还得继续滚**。
     * 早先 keep 分支没重建 YUV 平面，`yP` 还是 null，decodeLine 直接 return，
     * 表现就是"没切换成功 + 瀑布停了"。
     */
    @Test
    fun rollSwitchesFromRgbToYuvAndKeepsScrolling() {
        val rgb = SstvMode.SCOTTIE_S2
        val yuv = SstvMode.PD_50
        var lines = 0
        val dec = SstvDecoder(RATE, object : SstvDecoder.Listener {
            override fun onLine(mode: SstvMode, image: SstvImage, row: Int) { lines++ }
        }).apply { configure(freeRun = true, autoDetect = true, fallback = rgb, roll = true) }

        feed(SstvEncoder(rgb, pattern(rgb.width, rgb.height), RATE), dec, skip = 300_000, limit = 4 * RATE)
        val linesBefore = lines
        assertTrue("RGB 阶段应该在滚：$linesBefore", linesBefore >= 8)

        // 换成 PD 50：**必须带上 VIS 头**——滚屏模式下模式只认 VIS（和 robot36 一致），
        // 不再靠估计器猜
        val linesAtSwitch = lines
        feed(SstvEncoder(yuv, pattern(yuv.width, yuv.height), RATE), dec, limit = 8 * RATE)

        assertEquals("没自动改判成 PD 50：${dec.mode?.label}", yuv.id, dec.mode?.id)
        assertTrue(
            "改判后瀑布停了：$linesAtSwitch → $lines",
            lines > linesAtSwitch + 10
        )
    }

    /**
     * 手动换模式后瀑布不能停（setFallback 走 beginImage 的 keep 分支）。
     */
    @Test
    fun rollSurvivesManualModeSwitch() {
        val rgb = SstvMode.SCOTTIE_S2
        val yuv = SstvMode.PD_50
        var lines = 0
        val dec = SstvDecoder(RATE, object : SstvDecoder.Listener {
            override fun onLine(mode: SstvMode, image: SstvImage, row: Int) { lines++ }
        }).apply { configure(freeRun = true, autoDetect = true, fallback = rgb, roll = true) }

        feed(SstvEncoder(rgb, pattern(rgb.width, rgb.height), RATE), dec, limit = 4 * RATE)
        val before = lines

        dec.setFallback(yuv)
        val after = lines
        feed(SstvEncoder(yuv, pattern(yuv.width, yuv.height), RATE), dec, skip = 300_000, limit = 6 * RATE)

        assertEquals(yuv.id, dec.mode?.id)
        assertTrue("手动换模式后瀑布停了", lines > after + 8)
        assertTrue(before > 0)
    }

    /**
     * 用户实测：Robot 36 的信号被自动识别成 PD 90。
     *
     * 图像里的深色块会掉到 1200 Hz 附近，凑出 ~20 ms 宽的假脉冲；
     * 攒够 4 个 ~700 ms 的间隔，估计器就给出 PD 90。瀑布模式里必须挡住这些
     * 行中间的假脉冲，而且改判要连续两次才认。
     */
    @Test
    fun robot36IsNotMisdetectedAsPd90InRoll() {
        val m = SstvMode.ROBOT_36
        val dec = SstvDecoder(RATE).apply {
            configure(freeRun = true, autoDetect = true, fallback = SstvMode.PD_90, roll = true)
        }
        val rnd = java.util.Random(5)
        val enc = SstvEncoder(m, pattern(m.width, m.height), RATE)
        val buf = FloatArray(4096)
        var fed = 0
        while (fed < 12 * RATE) {
            val n = enc.read(buf, buf.size)
            if (n <= 0) break
            for (i in 0 until n) buf[i] += (rnd.nextGaussian() * 0.05).toFloat()
            dec.feed(buf, n)
            fed += n
        }
        assertEquals("自动识别跑偏了：${dec.mode?.label}", m.id, dec.mode?.id)
        assertTrue("行数太少：${dec.rowsDone}", dec.rowsDone >= 30)
    }

    /**
     * 整幅模式（持续解关）也要"从下往上"出图，且解满就停。
     *
     * 这样中途切持续解才能无缝接上：两种模式共用同一块滚屏缓冲。
     */
    @Test
    fun frameModeAlsoScrollsBottomUp() {
        val m = SstvMode.ROBOT_36
        val rows = ArrayList<Int>()
        var completes = 0
        val dec = SstvDecoder(RATE, object : SstvDecoder.Listener {
            override fun onLine(mode: SstvMode, image: SstvImage, row: Int) { rows += row }
            override fun onComplete(mode: SstvMode, image: SstvImage) { completes++ }
        }).apply { configure(freeRun = true, autoDetect = true, fallback = m, roll = false) }

        // 收满一整幅（240 行 × 150 ms ≈ 36 s）；这里只喂到刚过 40 行，看逐行回调
        feed(SstvEncoder(m, pattern(m.width, m.height), RATE), dec, limit = 8 * RATE)

        assertTrue("整幅模式没有逐行回调：${rows.size}", rows.size >= 20)
        // 行号必须是 0,1,2… 递增（从第 0 行往上顶）
        assertEquals((0 until rows.size).toList(), rows)
        assertEquals("没解满不该报完成", 0, completes)
    }

    /**
     * 收完一幅之后，底噪里的假同步不能把这张图清掉。
     *
     * 这是真机上报出来的问题：收满 240 行之后，房间里一个随机的 1200 Hz 抖动
     * 被当成"下一幅的开始"，画面当场变成全黑。断档只允许松开同步锁，
     * 真正的清屏要等新的一幅锁上。
     */
    @Test
    fun completedImageSurvivesSpuriousSync() {
        val m = SstvMode.ROBOT_36
        val src = pattern(m.width, m.height)
        val starts = ArrayList<SstvMode>()
        val dec = SstvDecoder(RATE, object : SstvDecoder.Listener {
            override fun onMode(mode: SstvMode, image: SstvImage) {
                starts += mode
            }
        }).apply {
            configure(freeRun = true, autoDetect = false, fallback = m)
        }
        feed(SstvEncoder(m, src, RATE), dec, limit = Int.MAX_VALUE)
        assertEquals(m.height, dec.rowsDone)
        val before = meanLuma(dec.image!!, m.height)
        val startsBefore = starts.size

        val silence = FloatArray(RATE / 2)
        dec.feed(silence, silence.size)
        // 一个 5 ms 的 1200 Hz 抖动：宽度落在同步的接受窗口里
        val pulse = FloatArray(RATE * 5 / 1000 + RATE / 2)
        for (i in 0 until RATE * 5 / 1000) {
            pulse[i] = (0.4 * kotlin.math.sin(2.0 * Math.PI * 1200.0 * i / RATE)).toFloat()
        }
        dec.feed(pulse, pulse.size)
        dec.feed(silence, silence.size)

        assertEquals("假同步把画面清掉了", startsBefore, starts.size)
        assertEquals("收好的图不该变", before, meanLuma(dec.image!!, m.height), 0.001)
    }

    /**
     * 一幅收满之后，等下一个"断档"再重开画面——收尾的那个同步不能把好图清掉。
     */
    @Test
    fun freeRunRestartsOnlyAfterGap() {
        val m = SstvMode.ROBOT_36
        val src = pattern(m.width, m.height)
        val starts = ArrayList<SstvMode>()
        val dec = SstvDecoder(RATE, object : SstvDecoder.Listener {
            override fun onMode(mode: SstvMode, image: SstvImage) {
                starts += mode
            }
        }).apply {
            configure(freeRun = true, autoDetect = false, fallback = m)
        }

        feed(SstvEncoder(m, src, RATE), dec, limit = Int.MAX_VALUE)
        // 收满之后画面必须还在（不能因为等下一幅而被清黑）
        assertEquals(m.height, dec.rowsDone)
        val firstCount = starts.size

        // 1 秒静音 + 第二幅
        val silence = FloatArray(RATE)
        dec.feed(silence, silence.size)
        assertEquals("静音期间不该重开画面", firstCount, starts.size)
        assertTrue("收满的图不该被清掉", meanLuma(dec.image!!, m.height) > 60.0)

        feed(SstvEncoder(m, src, RATE), dec, limit = 6 * RATE)
        assertTrue("断档之后没有重开新的一幅", starts.size > firstCount)
        assertEquals(m.id, dec.mode?.id)
    }
}
