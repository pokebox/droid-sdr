package cn.pokebox.droidsdr.ui.panel

import android.content.Context
import android.os.Bundle
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.MapView
import com.amap.api.maps.model.CameraPosition
import com.amap.api.maps.model.LatLng
import cn.pokebox.droidsdr.core.ChinaCoord
import cn.pokebox.droidsdr.core.LatLon
import cn.pokebox.droidsdr.ui.map.MapCamera
import cn.pokebox.droidsdr.ui.map.latLngDistanceKm
import cn.pokebox.droidsdr.ui.map.zoomForSpanKm
import kotlin.math.hypot

/**
 * 高德 3D 地图容器。
 *
 * MapView 是 View 体系，嵌进 Compose 要手动做两件事：
 * 1. 转发宿主的生命周期 —— 不转发时地图会在退到后台后停止瓦片加载，
 *    回前台一片灰，且 onDestroy 不调会漏掉 GL 纹理。
 * 2. 用 AndroidView 承载，尺寸由 Compose 约束给。
 */
@Composable
internal fun AmapContainer(
    modifier: Modifier = Modifier,
    initialCenter: LatLon? = null,
    initialZoom: Float = AMAP_DEFAULT_ZOOM,
    /** 从其它底图切过来时的相机快照（WGS-84）；不为空时优先于 initialCenter / initialZoom。 */
    initialCamera: MapCamera? = null,
    /** 轻点地图（按屏幕坐标回调）。传入后高德收不到这次点击，POI 不会被选中。 */
    onMapTap: ((Float, Float) -> Unit)? = null,
    onMapReady: (AMap) -> Unit = {}
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    // MapView 要在 factory 里创建、在别处使用，用 State 兜一下引用。
    // 只写一次，不会引起额外重组。
    val holder = remember { mutableStateOf<MapView?>(null) }
    // factory 只跑一次，回调要用最新的
    val tap = rememberUpdatedState(onMapTap)

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            // MapView 自己重写了 dispatchTouchEvent，挂在它身上的 OnTouchListener 根本不会被调用，
            // 所以必须在外面包一层，由外层决定这一次触摸给不给地图（见 [TapGateLayout]）。
            val mv = MapView(ctx)
            mv.onCreate(Bundle())
            holder.value = mv
            TapGateLayout(ctx) { x, y -> tap.value?.invoke(x, y) }
                .also {
                    it.addView(
                        mv,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    )
                }
        }
    )

    val mapView = holder.value
    LaunchedEffect(mapView) {
        val mv = mapView ?: return@LaunchedEffect
        val map = mv.map ?: return@LaunchedEffect
        map.uiSettings.apply {
            // 面板自己已经给了一排按钮，SDK 自带的会互相压
            isZoomControlsEnabled = false
            isScaleControlsEnabled = false
            isCompassEnabled = false
            isMyLocationButtonEnabled = false
            // 倾斜必须关掉：俯仰角下地图是透视投影，叠加层用的仿射近似会失效，
            // 飞机和距离圆会随位置漂移。旋转保留 —— 仿射矩阵能正确处理 bearing。
            isTiltGesturesEnabled = false
        }
        // 关掉高德自己的 POI 回调：真正的拦截在 setOnTouchListener 里（吞掉轻点的 UP），
        // 这里只是断掉 SDK 内部的 POI 点击链路，避免以后有人接监听器时又被弹窗。
        map.setTouchPoiEnable(false)
        val cam = initialCamera
        if (cam != null) {
            // 切换底图：沿用原中心（WGS-84 → GCJ-02）、方位角，并让屏幕上的纵向地理跨度
            // 等于原底图的 spanKm。高德 zoom 与实际米/像素的映射可能和通用墨卡托公式有偏差，
            // 所以先用粗换算落点，再用高德自己的投影实测一次实际跨度、按比例校正 zoom；
            // 最后夹到高德支持的范围 [AMAP_MIN_ZOOM, AMAP_MAX_ZOOM]（超限按最大/最小显示）。
            val g = ChinaCoord.wgs84ToGcj02(cam.lat, cam.lon)
            val target = LatLng(g.lat, g.lon)
            fun moveTo(zoom: Float) {
                runCatching {
                    map.moveCamera(
                        CameraUpdateFactory.newCameraPosition(
                            CameraPosition.Builder()
                                .target(target)
                                .zoom(zoom.coerceIn(AMAP_MIN_ZOOM, AMAP_MAX_ZOOM))
                                .tilt(0f)
                                .bearing(cam.bearing)
                                .build()
                        )
                    )
                }
            }
            fun correctZoom(retries: Int) {
                mv.postDelayed({
                    val ok = runCatching {
                        val h = mv.height
                        val w = mv.width
                        if (h < 2 || w < 2) return@runCatching false
                        val proj = map.projection
                        val center = proj.fromScreenLocation(android.graphics.Point(w / 2, h / 2))
                        val bottom = proj.fromScreenLocation(android.graphics.Point(w / 2, h))
                        val actual = latLngDistanceKm(
                            center.latitude, center.longitude,
                            bottom.latitude, bottom.longitude
                        ) * 2.0
                        if (!actual.isFinite() || actual <= 0.001) return@runCatching false
                        // 缩放每 +1 跨度减半：delta = log2(实际跨度 / 目标跨度)
                        val delta = kotlin.math.ln(actual / cam.spanKm) / kotlin.math.ln(2.0)
                        val cur = runCatching { map.cameraPosition.zoom }.getOrDefault(AMAP_DEFAULT_ZOOM)
                        moveTo((cur + delta).toFloat())
                        true
                    }.getOrDefault(false)
                    if (!ok && retries > 0) correctZoom(retries - 1)
                }, if (retries == 2) 60L else 180L)
            }
            mv.post {
                val hPx = mv.height.takeIf { it > 0 }
                    ?: mv.context.resources.displayMetrics.heightPixels
                moveTo(zoomForSpanKm(cam.spanKm, cam.lat, hPx))
                correctZoom(2)
            }
        } else if (initialCenter != null) {
            // 入参是 WGS-84，高德底图使用 GCJ-02，必须先转换，否则中心会偏几百米
            val g = ChinaCoord.wgs84ToGcj02(initialCenter.lat, initialCenter.lon)
            map.moveCamera(
                CameraUpdateFactory.newCameraPosition(
                    CameraPosition.Builder()
                        .target(LatLng(g.lat, g.lon))
                        .zoom(initialZoom.coerceIn(AMAP_MIN_ZOOM, AMAP_MAX_ZOOM))
                        .tilt(0f)
                        .bearing(0f)
                        .build()
                )
            )
        }
        onMapReady(map)
    }

    DisposableEffect(lifecycleOwner, mapView) {
        val mv = mapView
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mv?.onResume()
                Lifecycle.Event.ON_PAUSE -> mv?.onPause()
                Lifecycle.Event.ON_DESTROY -> mv?.onDestroy()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mv?.onDestroy()
        }
    }
}

/**
 * 默认缩放级别。
 *
 * 高德的 zoom 是 Web Mercator 级别：3 级约跨 1000 km，10 级约 40 km。
 * 地图页默认要看到 100 km 量级，取 8。
 */
const val AMAP_DEFAULT_ZOOM = 8f

/** 高德 3D 地图支持的缩放范围；切换底图时换算出的 zoom 会夹到这个区间。 */
const val AMAP_MIN_ZOOM = 3f
const val AMAP_MAX_ZOOM = 20f

/**
 * 触摸闸门：把"轻点"从高德手里拿走，其余手势原样转交。
 *
 * 三条踩过的坑：
 * - 不能在 Compose 层拦：AndroidView 之上只要有 Compose 节点接收指针事件，地图就完全
 *   收不到，拖动直接失效（实测）。
 * - 不能挂在 MapView 的 OnTouchListener 上：MapView 重写了 dispatchTouchEvent，
 *   挂在它身上的监听器根本不会被调用（实测点击照旧落标记）。
 * - 不能只吞 UP：高德选中 POI（落那个红色标记）发生在 DOWN，UP 时已经晚了。
 *
 * 所以包一层 ViewGroup 在 dispatchTouchEvent 里先扣住 DOWN：判定是拖动或多指，
 * 就把 DOWN 连同当前事件补发给地图；判定是轻点，就自己处理，地图全程不知道有这一下。
 * 补发用的是原始事件对象（坐标与时间戳不变），平移量和手指完全一致。
 *
 * 代价：双击缩放由高德自己识别，它收不到这两下，这里补一个 zoomIn。
 */
private class TapGateLayout(
    context: Context,
    private val onTap: (Float, Float) -> Unit
) : FrameLayout(context) {

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val doubleTapSlop = ViewConfiguration.get(context).scaledDoubleTapSlop
    private val doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout().toLong()
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()

    private var pending: MotionEvent? = null
    private var replaying = false
    private var injecting = false
    private var downAt = 0L
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        // 补发给自己时走正常流程，否则递归
        if (injecting) return super.dispatchTouchEvent(e)

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pending?.recycle()
                pending = MotionEvent.obtain(e)
                downAt = e.eventTime
                replaying = false
            }

            MotionEvent.ACTION_POINTER_DOWN -> beginReplay(e)

            MotionEvent.ACTION_MOVE -> {
                val down = pending
                if (!replaying && down != null &&
                    hypot(e.x - down.x, e.y - down.y) > slop
                ) {
                    beginReplay(e)
                } else if (replaying) {
                    inject(e)
                }
            }

            MotionEvent.ACTION_UP -> {
                if (replaying) inject(e) else handleTap(e)
                end()
            }

            MotionEvent.ACTION_CANCEL -> {
                if (replaying) inject(e)
                end()
            }

            else -> if (replaying) inject(e)
        }
        return true
    }

    private fun beginReplay(e: MotionEvent) {
        val down = pending ?: return
        replaying = true
        inject(down)
        inject(e)
    }

    private fun inject(e: MotionEvent) {
        injecting = true
        val copy = MotionEvent.obtain(e)
        try {
            super.dispatchTouchEvent(copy)
        } finally {
            injecting = false
            copy.recycle()
        }
    }

    private fun handleTap(e: MotionEvent) {
        if (e.eventTime - downAt >= longPressTimeout) return
        val isDouble = e.eventTime - lastTapAt < doubleTapTimeout &&
            hypot(e.x - lastTapX, e.y - lastTapY) < doubleTapSlop
        if (isDouble) {
            lastTapAt = 0L
            val map = (getChildAt(0) as? MapView)?.map
            runCatching { map?.animateCamera(CameraUpdateFactory.zoomIn()) }
            return
        }
        lastTapAt = e.eventTime
        lastTapX = e.x
        lastTapY = e.y
        onTap(e.x, e.y)
    }

    private fun end() {
        pending?.recycle()
        pending = null
        replaying = false
    }
}
