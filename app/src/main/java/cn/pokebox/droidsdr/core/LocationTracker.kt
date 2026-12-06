package cn.pokebox.droidsdr.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * 主动定位：跟踪模式打开时每秒向系统要一次最新坐标。
 *
 * 为什么不能只读 `getLastKnownLocation`：那是**缓存**，它自己不会变新。设备在动的时候
 * （车上、船上、飞机上），缓存会一直停在最后一次 fix 的地方，而本地 CPR 解码要靠这个
 * 参考点选分区——参考点偏了，解出来的坐标就可能整区偏掉（6° 纬度）。
 *
 * 所以这里在需要时真正注册位置更新（GPS + 网络），把最新的点交出去；关掉立刻注销，
 * 不为一个静置的设备白耗电。
 *
 * 只在有定位权限时工作；没有权限就什么都不做，不弹权限框（弹窗由调用方决定时机）。
 */
class LocationTracker(
    private val context: Context,
    /** 拿到可用的新点时回调（主线程）。 */
    private val onFix: (lat: Double, lon: Double, accuracyM: Float?) -> Unit
) {

    companion object {
        /** 缓存定位的有效期。超过它就不值得拿来当参考点。 */
        const val CACHED_STALE_MS = 30 * 60 * 1000L

        /** 现有参考点这么旧之后，即使新点更差也采纳——总比用一个停住的点强。 */
        private const val REPLACE_AFTER_MS = 5_000L

        /**
         * 挑一个最可信的**缓存**定位。
         *
         * 不能按 provider 固定顺序取：GPS 缓存可能是几小时前在另一个城市留下的，
         * 精度还写着 10 m，反而不如刚更新的网络位置。所以先按 [CACHED_STALE_MS]
         * 弃用过期项，再在新鲜的候选里挑精度最好的。
         */
        fun bestCachedFix(context: Context): Location? {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                ?: return null
            if (!hasPermission(context)) return null
            var best: Location? = null
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
                if (System.currentTimeMillis() - loc.time > CACHED_STALE_MS) continue
                if (accuracyOf(loc) < accuracyOf(best)) best = loc
            }
            return best
        }

        fun hasPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

        /** 精度未知（部分机型返回负数或没有 accuracy）排到最后。 */
        private fun accuracyOf(loc: Location?): Float {
            if (loc == null) return Float.MAX_VALUE
            return if (loc.hasAccuracy() && loc.accuracy > 0f) loc.accuracy else Float.MAX_VALUE
        }
    }

    private val lm: LocationManager?
        get() = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    @Volatile
    private var running = false

    /** 上一次采纳的点，用来压住 GPS 与网络定位之间的来回拉扯。 */
    private var last: Location? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            val prev = last
            // 两个 provider 会同时回调：明显更差的点只在现有参考过期后才采纳，
            // 否则地图上的"我"会每秒在两个位置之间跳几百米
            if (prev != null) {
                val ageMs = (loc.elapsedRealtimeNanos - prev.elapsedRealtimeNanos) / 1_000_000
                val worse = accuracyOf(loc) > accuracyOf(prev) * 1.5f
                if (worse && ageMs < REPLACE_AFTER_MS) return
            }
            last = loc
            val acc = if (loc.hasAccuracy() && loc.accuracy > 0f) loc.accuracy else null
            onFix(loc.latitude, loc.longitude, acc)
        }

        // 某些 ROM 在 provider 开关时回调，这里不需要做任何事：订阅还在，等下一个点即可
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    /** 开始（或继续保持）1 Hz 位置更新。没有权限/没有 provider 时返回 false。 */
    fun start(): Boolean {
        if (running) return true
        val manager = lm ?: return false
        if (!hasPermission(context)) return false

        var any = false
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            val enabled = runCatching { manager.isProviderEnabled(p) }.getOrDefault(false)
            if (!enabled) continue
            val ok = runCatching {
                // minTime 1 s、minDistance 0：跟踪模式下要的就是"每秒一个点"
                manager.requestLocationUpdates(p, 1_000L, 0f, listener, Looper.getMainLooper())
                true
            }.getOrDefault(false)
            any = any || ok
        }
        running = any
        // 起手先给一个缓存点：GPS 冷启动可能要十几秒，这段时间里参考点不该是空的
        bestCachedFix(context)?.let { loc ->
            last = loc
            val acc = if (loc.hasAccuracy() && loc.accuracy > 0f) loc.accuracy else null
            onFix(loc.latitude, loc.longitude, acc)
        }
        return any
    }

    fun stop() {
        if (!running) {
            last = null
            return
        }
        running = false
        last = null
        runCatching { lm?.removeUpdates(listener) }
    }

    val isRunning: Boolean get() = running
}
