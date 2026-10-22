package org.sdrpp.nativeapp

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import org.sdrpp.nativeapp.core.SdrController
import org.sdrpp.nativeapp.ui.SdrApp

/**
 * 入口。
 *
 * 与旧版的关键差别：不再继承 `NativeActivity`。旧版把整个界面交给 GLFW + ImGui 自绘，
 * Android 只提供一个 Surface；新版界面完全由 Compose 在 UI 线程绘制，
 * native 侧退化为"数据源与控制面"，不再参与渲染。
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 边到边：频谱需要延伸到状态栏与导航栏下方，靠 inset padding 而不是留白
        WindowCompat.setDecorFitsSystemWindows(window, false)

        // 启动时探一次编码器，方便在真机上确认 MP3/OGG 录制能不能用
        org.sdrpp.nativeapp.core.AudioEncoders.isAvailable(
            org.sdrpp.nativeapp.core.AudioEncoders.Format.MP3
        )

        setContent {
            val controller: SdrController = viewModel()
            SdrApp(controller)
        }
    }
}
