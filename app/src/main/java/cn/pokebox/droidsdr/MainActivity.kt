package cn.pokebox.droidsdr

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.pokebox.droidsdr.core.Integrity
import cn.pokebox.droidsdr.core.SdrController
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

        setContent {
            // 改包重签的版本直接拦在入口：不让它跑起来，校验才有意义
            val violation = remember { Integrity.violation(this) }
            if (violation != null) {
                IntegrityBlockScreen(violation) { finish() }
            } else {
                val controller: SdrController = viewModel()
                SdrApp(controller)
            }
        }
    }
}
