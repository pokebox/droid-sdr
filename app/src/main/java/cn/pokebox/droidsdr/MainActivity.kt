package cn.pokebox.droidsdr

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import cn.pokebox.droidsdr.core.Integrity
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.Settings
import cn.pokebox.droidsdr.core.actions.InputDispatcher
import cn.pokebox.droidsdr.core.actions.InputHub
import cn.pokebox.droidsdr.ui.IntegrityBlockScreen
import cn.pokebox.droidsdr.ui.SdrApp

/**
 * 入口。
 *
 * 与旧版的关键差别：不再继承 `NativeActivity`。旧版把整个界面交给 GLFW + ImGui 自绘，
 * Android 只提供一个 Surface；新版界面完全由 Compose 在 UI 线程绘制，
 * native 侧退化为"数据源与控制面"，不再参与渲染。
 */
class MainActivity : ComponentActivity() {

    /** 与 Compose 里 viewModel() 取到的是同一个实例（同一 ViewModelStore）。 */
    private val controller: SdrController by viewModels()

    private lateinit var input: InputDispatcher

    /** 校验结果只算一次：它会在每个按键事件里被读，不能每次都查 PackageManager。 */
    private val integrityOk: Boolean by lazy { Integrity.violation(this) == null }

    /** Android 13+ 前台服务的通知要用户授权，没授权时服务能跑但通知栏看不到状态。 */
    private val notifPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 拒绝也能用，只是没有常驻通知 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 只要应用在前台就不息屏（窗口标志只在应用可见时生效，
        // 切到后台会自动失效，不需要自己管生命周期）。
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        // 边到边：频谱需要延伸到状态栏与导航栏下方，靠 inset padding 而不是留白
        WindowCompat.setDecorFitsSystemWindows(window, false)

        // 输入映射：蓝牙媒体键靠 MediaSession，键盘/手柄靠 Activity 事件分发
        input = InputDispatcher(this, controller, lifecycleScope)
        input.focusPolicy = Settings(this).inputFocusPolicy
        input.start()
        InputHub.dispatcher = input

        setContent {
            // 改包重签的版本直接拦在入口：不让它跑起来，校验才有意义
            val violation = remember { Integrity.violation(this) }
            if (violation != null) {
                IntegrityBlockScreen(violation) { finish() }
            } else {
                SdrApp(controller)
            }
        }
    }

    /** 键盘/手柄按键：命中映射就消费，否则放行（音量键等不能被吞）。 */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (integrityOk && input.onKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    /** 手柄摇杆轴。 */
    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean {
        if (integrityOk) {
            input.logDiag(event)
            if (input.onMotionEvent(event)) return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onPause() {
        super.onPause()
        // 键盘/手柄只在前台有意义，退到后台就停掉轮询；MediaSession 保持 active，
        // 蓝牙键仍可后台控制（进程由 SdrService 维持）。
        input.stopTicking()
    }

    override fun onResume() {
        super.onResume()
        input.start()
    }

    override fun onDestroy() {
        input.stop()
        super.onDestroy()
    }
}
