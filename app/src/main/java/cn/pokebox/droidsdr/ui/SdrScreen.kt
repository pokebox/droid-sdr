package cn.pokebox.droidsdr.ui

import android.app.Activity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import cn.pokebox.droidsdr.core.ConnectionState
import cn.pokebox.droidsdr.core.BandChart
import cn.pokebox.droidsdr.core.BandEntry
import cn.pokebox.droidsdr.core.Settings
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.recordingElapsed
import cn.pokebox.droidsdr.ui.chart.SpectrumWaterfall
import cn.pokebox.droidsdr.ui.drawer.ControlSidePanel
import cn.pokebox.droidsdr.ui.panel.InputMappingOverlay
import cn.pokebox.droidsdr.ui.drawer.UiPrefs
import cn.pokebox.droidsdr.ui.panel.BookmarkPanel
import androidx.compose.runtime.saveable.rememberSaveable
import cn.pokebox.droidsdr.ui.panel.AdsbMapOverlay
import cn.pokebox.droidsdr.ui.panel.LocalOpenAdsbMap
import cn.pokebox.droidsdr.ui.map.RadarCoverage
import cn.pokebox.droidsdr.ui.panel.MixerScreen
import cn.pokebox.droidsdr.ui.panel.PocsagPanel
import cn.pokebox.droidsdr.ui.panel.AdsbPanel
import cn.pokebox.droidsdr.ui.panel.FftPanel
import cn.pokebox.droidsdr.ui.panel.FrequencyHeader
import cn.pokebox.droidsdr.ui.panel.ScannerPanel
import cn.pokebox.droidsdr.ui.panel.RecordPanel
import cn.pokebox.droidsdr.ui.panel.ChannelPanel
import cn.pokebox.droidsdr.ui.panel.SstvPanel
import cn.pokebox.droidsdr.ui.panel.LocalChannelEditable
import cn.pokebox.droidsdr.ui.panel.VfoPanel
import cn.pokebox.droidsdr.ui.panel.VfoStrip
import cn.pokebox.droidsdr.ui.theme.ColormapStyle
import cn.pokebox.droidsdr.ui.theme.Motion
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import cn.pokebox.droidsdr.ui.theme.useWideLayout
import cn.pokebox.droidsdr.core.i18n.tr

/**
 * 应用根。
 *
 * 布局只在这里分支：手机竖屏 = 频谱在上、VFO 与解调在下、菜单覆盖式抽屉；
 * 平板 = 中间频谱、左栏解调、右栏设备与显示参数。
 * 两种布局共用同一批组件，不复制任何交互逻辑。
 */
@Composable
fun SdrApp(controller: SdrController) {
    // 只订阅低频状态；频谱帧由图表在绘制阶段直接读，避免 20Hz 重组整棵树
    val state by controller.uiState.collectAsStateWithLifecycle()

    // 界面偏好（色图/主题）也持久化，跟设备参数一起走 SharedPreferences
    val ctx = LocalContext.current
    val prefsStore = remember(ctx) { Settings(ctx) }
    var prefs by remember {
        mutableStateOf(
            UiPrefs(
                darkTheme = prefsStore.darkTheme,
                colormap = ColormapStyle.entries.firstOrNull { it.id == prefsStore.colormap }
                    ?: ColormapStyle.Turbo,
                showWaterfall = prefsStore.showWaterfall
            )
        )
    }
    val onPrefsChange: (UiPrefs) -> Unit = { p ->
        prefs = p
        prefsStore.darkTheme = p.darkTheme
        prefsStore.colormap = p.colormap.id
        prefsStore.showWaterfall = p.showWaterfall
    }
    // 频段表：内置或用户导入的 CSV，导入后立刻反映到刻度条上
    var bands by remember(ctx) { mutableStateOf(BandChart.load(ctx)) }
    val reloadBands: () -> Unit = { bands = BandChart.load(ctx) }

    var panelOpen by remember { mutableStateOf(false) }
    // 调音台是全屏覆盖层：与主界面共用同一份状态，不改任何通道参数的所有权
    var mixerOpen by remember { mutableStateOf(false) }
    var tab by remember { mutableIntStateOf(0) }
    var showAdsbMap by rememberSaveable { mutableStateOf(false) }
    val adsbState by controller.adsb.state.collectAsStateWithLifecycle()

    // 天线覆盖范围挂在页面级而不是地图里：进出地图不丢已经积累的边界，
    // 关闭地图后仍在继续累计 —— 观察一小时再打开，看到的是一小时的覆盖。
    val coverage = remember { RadarCoverage() }
    var coverageOn by remember { mutableStateOf(false) }
    LaunchedEffect(adsbState, coverageOn) {
        if (coverageOn) coverage.ingest(adsbState.aircraft)
    }

    val wide = useWideLayout()

    // 横屏把系统状态栏收起来：550dp 高的屏上，那条黑边占 50dp（近 10%），
    // 而横屏看频谱时顶栏信息基本没用。下滑仍能临时唤出。
    val view = LocalView.current
    val activity = LocalContext.current as? Activity
    LaunchedEffect(wide) {
        val win = activity?.window ?: return@LaunchedEffect
        val ctl = WindowCompat.getInsetsController(win, view)
        if (wide) {
            ctl.hide(WindowInsetsCompat.Type.statusBars())
        } else {
            ctl.show(WindowInsetsCompat.Type.statusBars())
        }
        ctl.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    SdrTheme(darkTheme = prefs.darkTheme, tablet = wide) {
        Surface(modifier = Modifier.fillMaxSize(), color = SdrTheme.colors.bgBase) {
            Box(modifier = Modifier.fillMaxSize()) {
            // 地图是覆盖层而不是 Dialog：Dialog 的 window 在这版 Android 上
            // 拿不到整屏高度，底部列表会被裁掉一截。
            //
            // 地图打开时**直接把底层频谱界面移出组合**：频谱/瀑布在 ADS-B 模式下
            // 仍以 ~30 fps 推送并重绘整屏 FFT + 瀑布，地图盖在上面时它们完全不可见，
            // 却和地图抢 GPU/主线程，拖动缩放会明显掉帧。移出后地图独占渲染。
            if (!showAdsbMap) CompositionLocalProvider(LocalOpenAdsbMap provides { showAdsbMap = true }) {
            if (wide) {
                WideLayout(
                    state = state,
                    controller = controller,
                    prefs = prefs,
                    onPrefsChange = onPrefsChange,
                    tab = tab,
                    onTabChange = { tab = it },
                    panelOpen = panelOpen,
                    onPanelOpenChange = { panelOpen = it },
                    bands = bands,
                    onBandsReload = reloadBands,
                    onOpenMixer = { mixerOpen = true },
                )
            } else {
                PhoneLayout(
                    state = state,
                    controller = controller,
                    prefs = prefs,
                    onPrefsChange = onPrefsChange,
                    tab = tab,
                    onTabChange = { tab = it },
                    bands = bands,
                    onBandsReload = reloadBands,
                    panelOpen = panelOpen,
                    onPanelOpenChange = { panelOpen = it },
                    onOpenMixer = { mixerOpen = true },
                )
            }
            }
            if (mixerOpen) {
                MixerScreen(
                    state = state,
                    controller = controller,
                    onClose = { mixerOpen = false }
                )
            }
            if (showAdsbMap) {
                val imperial = state.imperialUnits
                AdsbMapOverlay(
                    adsb = adsbState,
                    imperial = imperial,
                    onToggleUnits = { controller.setImperialUnits(!imperial) },
                    onDismiss = { showAdsbMap = false },
                    coverage = coverage,
                    coverageOn = coverageOn,
                    onToggleCoverage = { coverageOn = !coverageOn },
                    trackingOn = state.trackingMode,
                    onSetTracking = { controller.setTrackingMode(it) }
                )
            }
            }
        }
    }
}

// ---------------------------------------------------------------- 手机竖屏

@Composable
private fun PhoneLayout(
    state: SdrUiState,
    controller: SdrController,
    prefs: UiPrefs,
    onPrefsChange: (UiPrefs) -> Unit,
    tab: Int,
    onTabChange: (Int) -> Unit,
    panelOpen: Boolean,
    onPanelOpenChange: (Boolean) -> Unit,
    bands: List<BandEntry>,
    onBandsReload: () -> Unit,
    onOpenMixer: () -> Unit
) {
    val landscape = LocalConfiguration.current.screenHeightDp < 600

    // 频谱区占多少比例（剩下的给 VFO 条 + 页签 + 面板）。可以拖分隔条改。
    var splitFraction by rememberSaveable {
        mutableFloatStateOf(if (landscape) 0.62f else 0.50f)
    }
    // 关瀑布时把频谱收成一条，开回来再恢复用户原来的比例
    var splitBeforeHide by rememberSaveable { mutableFloatStateOf(splitFraction) }
    LaunchedEffect(prefs.showWaterfall) {
        if (prefs.showWaterfall) {
            splitFraction = splitBeforeHide
        } else {
            splitBeforeHide = splitFraction
            splitFraction = 0.22f
        }
    }
    // 没有瀑布时允许拖得更小：那会儿频谱区里只剩一条曲线，没必要占 25%
    val minSplit = if (prefs.showWaterfall) 0.25f else 0.10f
    val maxSplit = if (prefs.showWaterfall) 0.78f else 0.60f

    Box(modifier = Modifier.fillMaxSize()) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val totalH = maxHeight
            // 先换成像素：分隔条的拖动量是 px，比例换算要同一单位
            val density = LocalDensity.current
            val totalHPx = with(density) { totalH.toPx() }
            Column(modifier = Modifier.fillMaxSize()) {
                TopBar(
                    state = state,
                    onMenuClick = { onPanelOpenChange(!panelOpen) },
                    onMixerClick = onOpenMixer,
                    menuOpen = panelOpen
                )
                FrequencyHeader(state = state, controller = controller)

                // 频谱 + 瀑布：块内还能再拖一次（FFT ↔ 瀑布），见 SpectrumWaterfall。
                // 这一层的分隔条管的是"频谱整体 vs 下方控件"，瀑布关掉后照样能拖。
                SpectrumWaterfall(
                    state = state,
                    waterfall = controller.waterfall,
                    colormap = prefs.colormap,
                    connected = state.connection == ConnectionState.Connected,
                    controller = controller,
                    bands = bands,
                    showWaterfall = prefs.showWaterfall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(splitFraction)
                )

                SplitterHandle(
                    onDrag = { dy ->
                        // 按整屏高度的比例算，手指位移和分隔条位移 1:1
                        val delta = dy / totalHPx
                        splitFraction = (splitFraction + delta).coerceIn(minSplit, maxSplit)
                    }
                )

                Divider(color = SdrTheme.colors.borderSubtle)
                LiveVfoStrip(state = state, controller = controller)
                Divider(color = SdrTheme.colors.borderSubtle)

                SdrTabRow(tab = tab, onTabChange = onTabChange)

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f - splitFraction)
                        // 手势导航条会压住最后一行控件，必须让出高度
                        .navigationBarsPadding()
                ) {
                    TabContent(tab, state, controller, prefs, onPrefsChange, Modifier.fillMaxSize())
                }
            }
        }

        // 抽屉覆盖在频谱之上（不是挤压布局）：调参数时仍能看到波形变化
        ControlDrawer(
            open = panelOpen,
            onClose = { onPanelOpenChange(false) },
            state = state,
            controller = controller,
            prefs = prefs,
            onPrefsChange = onPrefsChange,
            onBandsReload = onBandsReload,
            widthFraction = 0.86f
        )
    }
}

/**
 * 频谱与下方控件之间的分隔条：上下拖动改变两边的高度。
 *
 * 14dp 高 + 中间一根 4dp 的小握柄：再高会吃掉本就紧张的竖向空间，再窄手指按不准。
 * 只做上下拖动，不做点击展开/收起 —— 一个控件只干一件事。
 */
@Composable
private fun SplitterHandle(onDrag: (Float) -> Unit) {
    val c = SdrTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(14.dp)
            .pointerInput(Unit) {
                detectVerticalDragGestures { change, dragAmount ->
                    change.consume()
                    onDrag(dragAmount)
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .width(44.dp)
                .height(4.dp)
                .background(c.borderStrong, RoundedCornerShape(2.dp))
        )
    }
}

/**
 * 参数抽屉：从右侧滑出、覆盖在频谱上。
 *
 * 竖屏和横屏共用——参数不需要随时看着，占着版面只会把频谱挤窄。
 */
@Composable
private fun ControlDrawer(
    open: Boolean,
    onClose: () -> Unit,
    state: SdrUiState,
    controller: SdrController,
    prefs: UiPrefs,
    onPrefsChange: (UiPrefs) -> Unit,
    onBandsReload: () -> Unit,
    widthFraction: Float
) {
    if (!open) return
    var showInputMapping by remember { mutableStateOf(false) }

    // 抽屉是同一窗口内的覆盖层，返回键默认会直接结束 Activity；这里接管为"关抽屉"。
    // 输入映射打开时由它自己的 BackHandler 优先处理（后注册者优先）。
    BackHandler(enabled = !showInputMapping) { onClose() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable { onClose() }
    )
    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .fillMaxWidth(widthFraction)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            ControlSidePanel(
                state = state,
                controller = controller,
                prefs = prefs,
                onPrefsChange = onPrefsChange,
                onClose = onClose,
                onBandsReload = onBandsReload,
                onOpenInputMapping = { showInputMapping = true },
                modifier = Modifier.fillMaxSize()
            )
        }
    }

    // 覆盖层放在主窗口里（不是 Dialog）：硬件按键才能走 Activity.dispatchKeyEvent
    if (showInputMapping) {
        InputMappingOverlay(onDismiss = { showInputMapping = false })
    }
}

// ---------------------------------------------------------------- 平板

/**
 * 横屏宽布局：左栏（解调/录制/书签）+ 中间频谱。
 *
 * **右边不常驻参数面板**——连接参数不需要随时改，占着 320dp 只会把频谱挤窄。
 * 参数走抽屉，点右上角菜单才展开，和竖屏一致。手机横屏、平板横屏走同一套。
 */
@Composable
private fun WideLayout(
    state: SdrUiState,
    controller: SdrController,
    prefs: UiPrefs,
    onPrefsChange: (UiPrefs) -> Unit,
    tab: Int,
    onTabChange: (Int) -> Unit,
    panelOpen: Boolean,
    onPanelOpenChange: (Boolean) -> Unit,
    bands: List<BandEntry>,
    onBandsReload: () -> Unit,
    onOpenMixer: () -> Unit
) {
    val cfg = LocalConfiguration.current
    // 左栏宽度跟着屏幕走：手机横屏 1207dp 给 300dp 够了，平板再宽一点更好读
    val leftWidth = (cfg.screenWidthDp * 0.26f).coerceIn(280f, 360f).dp

    Box(modifier = Modifier.fillMaxSize()) {
    Row(
        modifier = Modifier
            .fillMaxSize()
            // 状态栏已经隐藏，只让开挖孔（横屏时挖孔在左侧）
            .displayCutoutPadding()
            .navigationBarsPadding()
    ) {
        // 左：解调控制（常驻，平板空间够）
        Column(
            modifier = Modifier
                .width(leftWidth)
                .fillMaxHeight()
                .background(SdrTheme.colors.bgBase)
        ) {
            // 不再单独放"解调"标题：下面三个 tab 已经把当前页写清楚了，
            // 这 48dp 留给内容更实在
            SdrTabRow(tab = tab, onTabChange = onTabChange)
            TabContent(tab, state, controller, prefs, onPrefsChange, Modifier.fillMaxSize())
        }

        Divider(color = SdrTheme.colors.borderSubtle, modifier = Modifier.width(1.dp).fillMaxHeight())

        // 中：频谱 + VFO
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            // 横屏不单独占一行标题栏：菜单按钮并进频率头右侧，顶部能省出 ~58dp
            FrequencyHeader(
                state = state,
                controller = controller,
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clickable { onOpenMixer() },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.Tune,
                                contentDescription = tr("调音台"),
                                tint = SdrTheme.colors.textSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clickable { onPanelOpenChange(!panelOpen) },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                androidx.compose.material.icons.Icons.Default.Menu,
                                contentDescription = tr("菜单"),
                                tint = if (panelOpen) SdrTheme.colors.accentPrimary else SdrTheme.colors.textSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            )
            SpectrumWaterfall(
                state = state,
                waterfall = controller.waterfall,
                colormap = prefs.colormap,
                connected = state.connection == ConnectionState.Connected,
                controller = controller,
                bands = bands,
                showWaterfall = prefs.showWaterfall,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            Divider(color = SdrTheme.colors.borderSubtle)
            LiveVfoStrip(state = state, controller = controller)
        }

    }

    // 抽屉：覆盖在频谱上，点菜单才出现
    ControlDrawer(
        open = panelOpen,
        onClose = { onPanelOpenChange(false) },
        state = state,
        controller = controller,
        prefs = prefs,
        onPrefsChange = onPrefsChange,
        onBandsReload = onBandsReload,
        widthFraction = 0.42f
    )
    }
}

// ---------------------------------------------------------------- 复用件

@Composable
private fun SdrTabRow(tab: Int, onTabChange: (Int) -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    // 六个功能模块。用 ScrollableTabRow：360dp 的屏上六个等分只剩 60dp 一格，
    // "ADS-B" 会被截成 "ADS…"，滚动式至少能完整显示当前项。
    val tabs = listOf(tr("解调"), tr("录制"), "SSTV", "POCSAG", tr("书签"), "ADS-B", "FFT", tr("扫描"), tr("链路"))

    ScrollableTabRow(
        selectedTabIndex = tab,
        containerColor = c.bgBase,
        contentColor = c.accentPrimary,
        edgePadding = 0.dp,
        divider = { Divider(color = c.borderSubtle) }
    ) {
        tabs.forEachIndexed { i, title ->
            Tab(
                selected = tab == i,
                onClick = { onTabChange(i) },
                selectedContentColor = c.accentPrimary,
                unselectedContentColor = c.textTertiary,
                text = { Text(title, style = t.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            )
        }
    }
}

@Composable
private fun TabContent(
    tab: Int,
    state: SdrUiState,
    controller: SdrController,
    prefs: UiPrefs,
    onPrefsChange: (UiPrefs) -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier) {
        when (tab) {
            // 通道是否可编辑由这里下发：VfoPanel 里所有滑块都读这个值，
            // 锁定态下真正禁用（不是"能拖但写不进去"）。
            0 -> CompositionLocalProvider(
                LocalChannelEditable provides (state.editingVfoId == state.selectedVfo?.id)
            ) { VfoPanel(state, controller) }
            1 -> RecordPanel(state, controller)
            2 -> SstvPanel(state, controller)
            3 -> PocsagPanel(state, controller)
            4 -> BookmarkPanel(state, controller)
            5 -> AdsbPanel(state, controller)
            6 -> FftPanel(state, controller, prefs, onPrefsChange)
            7 -> ScannerPanel(state, controller)
            else -> ChannelPanel(state, controller)
        }
    }
}

@Composable
private fun TopBar(
    state: SdrUiState,
    onMenuClick: () -> Unit,
    menuOpen: Boolean,
    /** 调音台入口，放在菜单按钮左边；为 null 时不显示。 */
    onMixerClick: (() -> Unit)? = null,
    showMenu: Boolean = true,
    /** 横屏紧凑：34dp 高，标题小一号。 */
    compact: Boolean = false
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Row(
        modifier = Modifier
            .fillMaxWidth()
            // targetSdk 35 强制 edge-to-edge，不加这个标题会被状态栏覆盖
            .statusBarsPadding()
            .height(if (compact) 34.dp else 44.dp)
            .background(c.bgBase)
            .padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "droidSDR",
            style = if (compact) t.body else t.title,
            fontWeight = FontWeight.SemiBold,
            color = c.textPrimary
        )
        Spacer(Modifier.width(10.dp))

        Box(
            modifier = Modifier
                .size(6.dp)
                .background(
                    when (state.connection) {
                        ConnectionState.Connected -> c.success
                        ConnectionState.Connecting, ConnectionState.Scanning -> c.warning
                        ConnectionState.Error -> c.danger
                        ConnectionState.Disconnected -> c.textTertiary
                    },
                    RoundedCornerShape(3.dp)
                )
        )

        Spacer(Modifier.weight(1f))

        // 录制状态：拔线自动收尾后显示绿色"已自动保存 + 定格时长"，
        // 正常录制中是红色 REC。两者都不占位时右侧自然收窄。
        if (state.recording.autoSaved) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.CheckCircle,
                    contentDescription = tr("已自动保存"),
                    tint = c.success,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = tr("已自动保存 {t}", "t" to recordingElapsed(state.recording.elapsedMs)),
                    style = t.caption,
                    color = c.success
                )
            }
            Spacer(Modifier.width(8.dp))
        } else if (state.recording.active) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.FiberManualRecord,
                    contentDescription = tr("录制中"),
                    tint = c.danger,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "REC",
                    style = t.caption,
                    color = c.danger
                )
            }
            Spacer(Modifier.width(8.dp))
        }

        if (onMixerClick != null && showMenu) {
            IconButton(onClick = onMixerClick) {
                Icon(
                    Icons.Default.Tune,
                    contentDescription = tr("调音台"),
                    tint = c.textSecondary,
                    modifier = Modifier.size(21.dp)
                )
            }
        }

        if (showMenu) {
            IconButton(onClick = onMenuClick) {
                Icon(
                    Icons.Default.Menu,
                    contentDescription = if (menuOpen) tr("关闭菜单") else tr("打开菜单"),
                    tint = if (menuOpen) c.accentPrimary else c.textSecondary,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

/**
 * 侧栏展开/收起。
 *
 * 必须独立成函数：在 ColumnScope 里直接调用会选中 ColumnScope 重载，接收者不匹配会编译失败。
 */
@Composable
private fun PanelSlide(visible: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInHorizontally(initialOffsetX = { it }, animationSpec = tween(Motion.Md)),
        exit = slideOutHorizontally(targetOffsetX = { it }, animationSpec = tween(Motion.Md))
    ) {
        content()
    }
}

/**
 * 通道条 + 20fps 电平。
 *
 * 电平流的 collect 必须落在这一层：放到 [SdrApp] 里订阅，20fps 会把整个界面
 * （频谱、面板、抽屉）一起重组。这一层之下只有几个 32dp 的小 chip，代价可忽略。
 */
@Composable
private fun LiveVfoStrip(state: SdrUiState, controller: SdrController) {
    val levels by controller.levels.collectAsStateWithLifecycle()
    VfoStrip(state = state, controller = controller, levels = levels)
}
