package cn.pokebox.droidsdr.ui.panel

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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

/**
 * 高德 3D 地图容器。
 *
 * MapView 是 View 体系，嵌进 Compose 要手动做两件事：
 * 1. 转发宿主的生命周期 —— 不转发时地图会在退到后台后停止瓦片加载，
 *    回前台一片灰，且 onDestroy 不调会漏掉 GL 纹理。
 * 2. 用 AndroidView 承载，尺寸由 Compose 约束给。
 */
@Composable
fun AmapContainer(
    modifier: Modifier = Modifier,
    initialCenter: LatLon? = null,
    initialZoom: Float = AMAP_DEFAULT_ZOOM,
    onMapReady: (AMap) -> Unit = {}
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    // MapView 要在 factory 里创建、在别处使用，用 State 兜一下引用。
    // 只写一次，不会引起额外重组。
    val holder = remember { mutableStateOf<MapView?>(null) }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            MapView(ctx).also { mv ->
                mv.onCreate(Bundle())
                holder.value = mv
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
        if (initialCenter != null) {
            map.moveCamera(
                CameraUpdateFactory.newCameraPosition(
                    CameraPosition.Builder()
                        .target(LatLng(initialCenter.lat, initialCenter.lon))
                        .zoom(initialZoom)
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
