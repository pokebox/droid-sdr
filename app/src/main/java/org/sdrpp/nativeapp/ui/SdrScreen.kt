package org.sdrpp.nativeapp.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.sdrpp.nativeapp.R
import org.sdrpp.nativeapp.core.ConnectionState
import org.sdrpp.nativeapp.core.SdrController
import org.sdrpp.nativeapp.core.SdrUiState
import org.sdrpp.nativeapp.ui.chart.SpectrumWaterfall
import org.sdrpp.nativeapp.ui.drawer.ControlSidePanel
import org.sdrpp.nativeapp.ui.drawer.UiPrefs
import org.sdrpp.nativeapp.ui.panel.BookmarksTab
import org.sdrpp.nativeapp.ui.panel.DemodTab
import org.sdrpp.nativeapp.ui.panel.RecordingTab
import org.sdrpp.nativeapp.ui.panel.TuningBar
import org.sdrpp.nativeapp.ui.theme.Motion
import org.sdrpp.nativeapp.ui.theme.SdrTheme
import org.sdrpp.nativeapp.ui.theme.isTabletWidth

/**
 * 应用根。
 *
 * 布局切换只发生在这里：三个 Tab、频谱、抽屉都是同一份实现，
 * 手机与平板的差异仅体现在"区域如何摆放"和"间距档位"，不复制 UI 逻辑。
 */
@Composable
fun SdrApp(controller: SdrController) {
    val state by controller.uiState.collectAsStateWithLifecycle()
    val spectrum by controller.spectrum.collectAsStateWithLifecycle()
    val peak by controller.peakHold.collectAsStateWithLifecycle()

    var prefs by remember { mutableStateOf(UiPrefs()) }
    var panelOpen by remember { mutableStateOf(false) }
    var tab by remember { mutableIntStateOf(0) }

    val tablet = isTabletWidth()

    // 插件参数树。P1 用固定样例验证渲染管线；P2 换成从 JNI 收到的 DrawList 解码结果。

    SdrTheme(darkTheme = prefs.darkTheme, tablet = tablet) {
        Surface(modifier = Modifier.fillMaxSize(), color = SdrTheme.colors.bgBase) {
            if (tablet) {
                TabletLayout(
                    state = state,
                    spectrum = spectrum,
                    peak = peak,
                    controller = controller,
                    prefs = prefs,
                    onPrefsChange = { prefs = it },
                    tab = tab,
                    onTabChange = { tab = it },
                )
            } else {
                PhoneLayout(
                    state = state,
                    spectrum = spectrum,
                    peak = peak,
                    controller = controller,
                    prefs = prefs,
                    onPrefsChange = { prefs = it },
                    tab = tab,
                    onTabChange = { tab = it },
                    panelOpen = panelOpen,
                    onPanelOpenChange = {
                        panelOpen = it
                        // 面板打开时降到 30fps，把算力让给滚动与手势
                        controller.setLowPowerMode(it)
                    }
                )
            }
        }
    }
}

// ---------------------------------------------------------------- 手机竖屏

@Composable
private fun PhoneLayout(
    state: SdrUiState,
    spectrum: FloatArray,
    peak: FloatArray,
    controller: SdrController,
    prefs: UiPrefs,
    onPrefsChange: (UiPrefs) -> Unit,
    tab: Int,
    onTabChange: (Int) -> Unit,
    panelOpen: Boolean,
    onPanelOpenChange: (Boolean) -> Unit
) {
    val d = SdrTheme.dimen

    Column(modifier = Modifier.fillMaxSize()) {
        TopBar(
            state = state,
            onMenuClick = { onPanelOpenChange(!panelOpen) },
            menuOpen = panelOpen
        )

        // 上半屏：频谱 + 瀑布。比例固定 46%，保证"一眼看到信号"的垂直空间。
        SpectrumWaterfall(
            state = state,
            spectrum = spectrum,
            peakHold = peak,
            waterfall = controller.waterfall,
            colormap = prefs.colormap,
            connected = state.connection == ConnectionState.Connected,
            controller = controller,
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.46f)
        )

        Divider(color = SdrTheme.colors.borderSubtle)

        // 调谐条常驻：任何 Tab 下都必须能立刻改频率
        TuningBar(state = state, controller = controller)

        Divider(color = SdrTheme.colors.borderSubtle)

        // TabRow 是控制区的兄弟节点，不随内容滚动
        SdrTabRow(tab = tab, onTabChange = onTabChange)

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.54f)
                // 手势导航条会压住最后一行控件，必须让出高度
                .navigationBarsPadding()
        ) {
            TabContent(
                tab = tab,
                state = state,
                controller = controller,
                modifier = Modifier.fillMaxSize()
            )

            // 侧边面板只在控制区内展开，上半屏频谱保持可见
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    // 控制区的 86%，露出一条内容暗示"可收起"
                    .fillMaxWidth(0.86f)
                    .padding(start = d.spaceSm)
            ) {
                PanelSlide(visible = panelOpen) {
                    ControlSidePanel(
                        state = state,
                        controller = controller,
                        prefs = prefs,
                        onPrefsChange = onPrefsChange,
                        onClose = { onPanelOpenChange(false) },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 平板

@Composable
private fun TabletLayout(
    state: SdrUiState,
    spectrum: FloatArray,
    peak: FloatArray,
    controller: SdrController,
    prefs: UiPrefs,
    onPrefsChange: (UiPrefs) -> Unit,
    tab: Int,
    onTabChange: (Int) -> Unit,
) {
    // 左栏默认收起：平板上频谱空间最宝贵，要调设备参数时再展开。
    // 展开后是挤压式（频谱让位），不是覆盖——覆盖会挡住刚看到的波形。
    var leftOpen by remember { mutableStateOf(false) }

    // 三栏各自贴着屏幕边缘，必须自己消费系统栏 inset，否则左栏标题会被状态栏压住
    Row(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        AnimatedVisibility(
            visible = leftOpen,
            enter = expandHorizontally(animationSpec = tween(Motion.Md)),
            exit = shrinkHorizontally(animationSpec = tween(Motion.Md))
        ) {
            Row {
                ControlSidePanel(
                    state = state,
                    controller = controller,
                    prefs = prefs,
                    onPrefsChange = onPrefsChange,
                    onClose = { leftOpen = false },
                    showClose = true,
                    modifier = Modifier
                        .width(SdrTheme.dimen.drawerRailWidth)
                        .fillMaxHeight()
                )
                Divider(
                    color = SdrTheme.colors.borderSubtle,
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                )
            }
        }

        // 中栏：频谱 + 调谐
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            TopBar(state = state, onMenuClick = { leftOpen = !leftOpen }, menuOpen = leftOpen, showMenu = true)
            SpectrumWaterfall(
                state = state,
                spectrum = spectrum,
                peakHold = peak,
                waterfall = controller.waterfall,
                colormap = prefs.colormap,
                connected = state.connection == ConnectionState.Connected,
                controller = controller,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )
            Divider(color = SdrTheme.colors.borderSubtle)
            TuningBar(state = state, controller = controller)
        }

        Divider(
            color = SdrTheme.colors.borderSubtle,
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
        )

        // 右栏：解调与控制
        Column(
            modifier = Modifier
                .width(SdrTheme.dimen.drawerRailWidth)
                .fillMaxHeight()
        ) {
            SdrTabRow(tab = tab, onTabChange = onTabChange)
            TabContent(
                tab = tab,
                state = state,
                controller = controller,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

// ---------------------------------------------------------------- 复用件

@Composable
private fun SdrTabRow(tab: Int, onTabChange: (Int) -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val tabs = listOf(
        stringResource(R.string.demod_title),
        stringResource(R.string.action_bookmarks),
        stringResource(R.string.action_record)
    )

    TabRow(
        selectedTabIndex = tab,
        containerColor = c.bgBase,
        contentColor = c.accentPrimary,
        divider = { Divider(color = c.borderSubtle) }
    ) {
        tabs.forEachIndexed { i, title ->
            Tab(
                selected = tab == i,
                onClick = { onTabChange(i) },
                selectedContentColor = c.accentPrimary,
                unselectedContentColor = c.textTertiary,
                text = {
                    Text(
                        text = title,
                        style = t.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            )
        }
    }
}

@Composable
private fun TabContent(
    tab: Int,
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier) {
        when (tab) {
            0 -> DemodTab(state, controller)
            1 -> BookmarksTab(state, controller)
            else -> RecordingTab(state, controller)
        }
    }
}

@Composable
private fun TopBar(
    state: SdrUiState,
    onMenuClick: () -> Unit,
    menuOpen: Boolean,
    showMenu: Boolean = true
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Row(
        modifier = Modifier
            .fillMaxWidth()
            // targetSdk 35 下系统强制 edge-to-edge，不加这个会让标题压在状态栏时间上
            .statusBarsPadding()
            .height(d.appBarHeight)
            .background(c.bgBase)
            .padding(start = d.spaceLg, end = d.spaceSm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.app_name),
            style = t.title,
            color = c.textPrimary
        )
        Spacer(Modifier.width(d.spaceSm))

        // 连接状态点
        val dot = when (state.connection) {
            ConnectionState.Connected -> c.success
            ConnectionState.Connecting, ConnectionState.Scanning -> c.warning
            ConnectionState.Error -> c.danger
            ConnectionState.Disconnected -> c.textTertiary
        }
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(dot, RoundedCornerShape(d.radiusFull))
        )

        Spacer(Modifier.weight(1f))

        if (state.recording.active) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.FiberManualRecord,
                    contentDescription = stringResource(R.string.action_recording),
                    tint = c.danger,
                    modifier = Modifier.size(d.iconSm)
                )
                Spacer(Modifier.width(d.spaceXs))
                Text(
                    text = state.recording.fileName.ifEmpty { stringResource(R.string.action_recording) },
                    style = t.caption,
                    color = c.danger,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.width(120.dp)
                )
            }
            Spacer(Modifier.width(d.spaceSm))
        }

        if (showMenu) {
            IconButton(onClick = onMenuClick) {
                Icon(
                    Icons.Default.Menu,
                    contentDescription = stringResource(if (menuOpen) R.string.drawer_close else R.string.drawer_open),
                    tint = if (menuOpen) c.accentPrimary else c.textSecondary,
                    modifier = Modifier.size(d.iconLg)
                )
            }
        }
    }
}

/**
 * 侧边面板的滑入 / 滑出。
 *
 * 必须独立成函数：在 ColumnScope 里直接调用 AnimatedVisibility 时，编译器会选中
 * `ColumnScope.AnimatedVisibility` 重载，而当下的接收者是 BoxScope，直接编译失败。
 * 放到顶层函数后只剩下通用重载，作用域问题消失。
 */
@Composable
private fun PanelSlide(visible: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInHorizontally(
            initialOffsetX = { it },
            animationSpec = tween(Motion.Md)
        ),
        exit = slideOutHorizontally(
            targetOffsetX = { it },
            animationSpec = tween(Motion.Md)
        )
    ) {
        content()
    }
}

