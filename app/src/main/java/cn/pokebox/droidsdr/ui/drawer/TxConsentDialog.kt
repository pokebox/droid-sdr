package cn.pokebox.droidsdr.ui.drawer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import cn.pokebox.droidsdr.core.i18n.tr

/**
 * 发射功能安全须知。
 *
 * 规则：**必须滑到底部**才能点"同意并开启"。目的是让"发射受管制"这件事
 * 不被一次误触跳过——无线电发射干扰航空、铁路是能判刑的，不是提示一句就够。
 *
 * 内容判定用 `scroll.value >= scroll.maxValue`：内容比视口短时 maxValue 为 0，
 * 条目直接可点，不会卡在一个永远滑不到底的弹窗里。
 */
@Composable
fun TxConsentDialog(
    onAgree: () -> Unit,
    onDismiss: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val scroll = rememberScrollState()
    // 滚动位置用 derivedStateOf 包一层：每帧都在变，但只有"是否到底"翻转时才需要重组
    val atBottom by remember { derivedStateOf { scroll.value >= scroll.maxValue } }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            color = c.bgSurface,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.widthIn(max = 560.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(tr("无线电发射 · 安全须知"), style = t.title, color = c.textPrimary)
                Spacer(Modifier.height(4.dp))
                Text(
                    tr("开启后本机可以向外发射无线电信号。发射功能仅供测试和学习使用，请逐条读完再决定。"),
                    style = t.caption,
                    color = c.textHint
                )

                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .background(c.bgBase, RoundedCornerShape(8.dp))
                        .verticalScroll(scroll)
                        .padding(12.dp)
                ) {
                    NoticeBody()
                }

                Spacer(Modifier.height(8.dp))
                Text(
                    if (atBottom) tr("已阅读至底部，可以确认开启。") else tr("请向下滑动读完全文，滑到底部后才能确认。"),
                    style = t.caption,
                    color = if (atBottom) c.success else c.warning,
                    fontSize = 10.sp
                )

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) { Text(tr("不同意")) }
                    TextButton(
                        enabled = atBottom,
                        onClick = onAgree
                    ) {
                        Text(
                            tr("已阅知并同意，开启发射"),
                            color = if (atBottom) c.danger else c.textDisabled
                        )
                    }
                }
            }
        }
    }
}

/**
 * 须知正文。
 *
 * 写明功能定位、授权前提、禁止场景、法律后果与责任承担；
 * "仅供测试和学习使用"不替代对使用者责任与免责条款的说明。
 */
@Composable
private fun NoticeBody() {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Section(c, t, tr("一、功能定位与适用范围")) {
        Para(
            c,
            tr("本应用的无线电发射功能（对讲 PTT、SSTV 电台发送、IQ 录音回放发射等）") +
                tr("仅供测试和学习使用，且仅可在已取得合法授权的条件下进行。") +
                tr("未取得授权时，请勿开启，也不得将本功能用于实际通信、商业运营或任何违法活动。")
        )
    }

    Section(c, t, tr("二、合法使用的前提")) {
        Para(c, tr("1. 设置、使用无线电台（站），应当依照《中华人民共和国无线电管理条例》取得无线电台执照，并使用无线电管理机构指配的频率。"))
        Para(c, tr("2. 无线电发射设备应当取得型号核准；不得擅自改变核定的频率、功率、带宽、天线等参数。"))
        Para(c, tr("3. 仅在本人持有相应操作资格（如业余电台操作证书），或经设备、频率权利人书面授权的范围内发射。"))
        Para(c, tr("4. 使用业余频段时，应当遵守业余无线电管理规定，按规定使用呼号与识别信息。"))
    }

    Section(c, t, tr("三、严禁行为")) {
        Para(c, tr("1. 严禁在航空、铁路、水上、公安、消防、应急、电力、广播、卫星、射电天文等专用频率上发射，或对其造成干扰。"))
        Para(c, tr("2. 严禁以干扰、压制、冒充、欺骗等方式妨碍他人合法的无线电业务。"))
        Para(c, tr("3. 严禁在机场、车站、港口、军事管理区等敏感区域周边进行发射。"))
        Para(c, tr("4. 严禁发射虚假呼号、伪造识别信息，或用于诈骗、骚扰等违法内容。"))
    }

    Section(c, t, tr("四、法律后果")) {
        Para(c, tr("1. 擅自设置、使用无线电台（站）或擅自使用无线电频率的，由无线电管理机构责令改正、没收设备并处罚款；构成违反治安管理行为的，依照《中华人民共和国治安管理处罚法》予以处罚。"))
        Para(c, tr("2. 干扰无线电通讯秩序，情节严重的，依照《中华人民共和国刑法》第二百八十八条（扰乱无线电通讯管理秩序罪）追究刑事责任；破坏广播电视设施、公用电信设施的，依照第一百二十四条处理。"))
        Para(c, tr("3. 因发射干扰导致航空器、列车、船舶失去通信或导航，或者引发交通、电力、医疗等事故，危害公共安全的，可能构成以危险方法危害公共安全罪等更重的罪名，依法承担刑事责任。"))
        Para(c, tr("4. 造成他人人身伤害或财产损失的，依法承担民事赔偿责任。"))
    }

    Section(c, t, tr("五、使用者的责任")) {
        Para(c, tr("1. 每次发射前确认：频率已获授权、功率与天线符合规定、周边无敏感用户与设施。"))
        Para(c, tr("2. 调试时尽量使用假负载或屏蔽箱，避免向空间辐射。"))
        Para(c, tr("3. 一旦发现可能造成干扰，立即停止发射。"))
        Para(c, tr("4. 使用者应妥善保管设备、发射总开关及本应用，避免他人未经授权使用；因转交、借用或设备失控引发的后果同样由使用者承担。"))
    }

    Section(c, t, tr("六、免责声明")) {
        Para(c, tr("1. 本应用按“现状”提供，不对适销性、特定用途适用性及不侵权作任何明示或暗示担保；软件许可条款中的免责约定同样适用于发射功能。"))
        Para(c, tr("2. 开发者与贡献者仅提供软件工具，不申请、不提供无线电执照、频率指配或设备型号核准，也不参与、不控制、不审核、不批准任何用户的具体发射行为。"))
        Para(c, tr("3. 用户开启发射总开关或实施任何发射行为，即视为已阅读、理解并同意：由本人独立判断发射的合法性与安全性，并自行承担全部法律责任与后果。"))
        Para(c, tr("4. 在法律允许的最大范围内，开发者与贡献者不对因使用、误用或无法使用本应用发射功能造成的任何直接或间接损失、无线电干扰、设备损坏、行政处罚、民事赔偿或刑事责任承担责任。"))
        Para(c, tr("5. 如不认同上述条款，请勿开启发射总开关，并停止使用相关功能。"))
    }

    Section(c, t, tr("七、其他")) {
        Para(c, tr("本应用默认仅接收。发射总开关默认关闭，开启后每次发射仍需用户主动操作。关闭总开关会立刻停止正在进行的发射。"))
    }
}

@Composable
private fun Section(
    c: cn.pokebox.droidsdr.ui.theme.SdrColors,
    t: cn.pokebox.droidsdr.ui.theme.SdrTypography,
    title: String,
    content: @Composable () -> Unit
) {
    Spacer(Modifier.height(10.dp))
    Text(title, style = t.controlLabel, color = c.textPrimary, fontSize = 12.sp)
    Spacer(Modifier.height(4.dp))
    content()
}

@Composable
private fun Para(c: cn.pokebox.droidsdr.ui.theme.SdrColors, text: String) {
    Text(
        text = text,
        color = c.textSecondary,
        fontSize = 11.sp,
        lineHeight = 17.sp,
        modifier = Modifier.padding(bottom = 5.dp)
    )
}
