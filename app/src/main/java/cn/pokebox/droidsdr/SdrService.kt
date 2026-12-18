package cn.pokebox.droidsdr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * 接收期间的前台服务。
 *
 * 两个问题都由它解决：
 * 1. **被后台杀掉**：没有前台服务时进程只是普通 cached 进程，ColorOS 这类 ROM 会在
 *    息屏几分钟后就回收；进了前台服务，进程优先级和"用户可见"同级，不会随便被杀。
 * 2. **息屏后声音一段一段**：息屏后 CPU 会降频甚至进 suspend，AudioTrack 的写线程
 *    拿不到时间片就断流。这里同时持一个 PARTIAL_WAKE_LOCK，保证解调/写入线程一直有 CPU。
 *
 * 生命周期与"连接"绑定：连上时 start，断开时 stop。用 START_NOT_STICKY ——
 * 进程被系统收掉后就算把服务拉起来，native 引擎和 USB 句柄也都没了，
 * 重启一个空服务只会让通知栏留个假状态。
 */
class SdrService : Service() {

    companion object {
        private const val CHANNEL_ID = "sdr_running"
        private const val NOTIF_ID = 1001
        private const val ACTION_START = "cn.pokebox.droidsdr.START"
        private const val ACTION_STOP = "cn.pokebox.droidsdr.STOP"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_TEXT = "text"

        /** 连接成功后调用。文本一般是"103.400 MHz NFM"。 */
        fun start(ctx: Context, title: String, text: String) {
            val i = Intent(ctx, SdrService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
            }
            ContextCompat.startForegroundService(ctx, i)
        }

        /** 更新通知文字（频道/频率变了）。服务没起来时是空操作。 */
        fun update(ctx: Context, title: String, text: String) {
            val i = Intent(ctx, SdrService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
            }
            runCatching { ctx.startService(i) }
        }

        /**
         * 停止并移除常驻通知。
         *
         * 用 [Context.stopService] 而不是发一个 ACTION_STOP 让服务自己退出：后者是
         * `startService`，在应用处于后台时（息屏、拔线那一刻）会被系统拒绝
         * （background start not allowed），异常一吞，服务就永远停不下来，
         * 通知栏一直挂着"正在接收"。stopService 没有这个限制。
         */
        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, SdrService::class.java)) }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything()
                return START_NOT_STICKY
            }
            else -> {
                val title = intent?.getStringExtra(EXTRA_TITLE) ?: getString(R.string.app_name)
                val text = intent?.getStringExtra(EXTRA_TEXT) ?: ""
                startForeground(NOTIF_ID, buildNotification(title, text))
                acquireWakeLock()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        // 无论是走 ACTION_STOP 还是被 stopService 直接销毁，都要显式撤掉前台状态：
        // 只依赖系统自动清理的话，个别 ROM 会把通知留到进程下次启动。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        } else {
            @Suppress("DEPRECATION")
            runCatching { stopForeground(true) }
        }
        super.onDestroy()
    }

    private fun stopEverything() {
        releaseWakeLock()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        // 不设超时：生命周期与连接绑定，断开时由 stopEverything() 释放。
        // 设超时反而会在长时间守听时悄悄失效，那时又不报错，很难查。
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "droidSDR:rx").apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
    }

    private fun buildNotification(title: String, text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    cn.pokebox.droidsdr.core.i18n.tr("接收状态"),
                    // LOW：不出声、不弹横幅。它只是"我在跑"的常驻提示，
                    // 用 DEFAULT 会在每次连接时"叮"一下，纯噪音。
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setShowBadge(false)
                    enableVibration(false)
                }
            )
        }

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rx)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }
}
