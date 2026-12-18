package cn.pokebox.droidsdr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import cn.pokebox.droidsdr.core.i18n.tr

/**
 * 身份校验失败时的阻断页。
 *
 * 不给"继续使用"的入口：改包重签的版本不该跑起来，否则校验只是提示。
 * 文案只讲事实（包名/签名不符），不解释实现，也不指责用户。
 */
@Composable
fun IntegrityBlockScreen(detail: String, onExit: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bgBase)
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            tr("完整性校验未通过"),
            style = t.title,
            color = c.danger,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(12.dp))
        Text(
            detail,
            style = t.body,
            color = c.textSecondary,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(20.dp))
        TextButton(onClick = onExit) {
            Text(tr("退出"), style = t.label, color = c.accentPrimary)
        }
    }
}
