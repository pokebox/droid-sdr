package cn.pokebox.droidsdr.ui.panel

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.sstv.SstvMode
import cn.pokebox.droidsdr.core.sstv.SstvRoute
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import java.util.Locale
import kotlin.math.roundToInt
import cn.pokebox.droidsdr.core.i18n.tr
import cn.pokebox.droidsdr.core.i18n.trn

/**
 * SSTV 页。
 *
 * 只放控件和状态，不写说明文字：这块在手机上只有 300dp 高，
 * 一句 30 字的说明就吃掉一整行控件的位置，而用户看过一次就懂了。
 * 需要解释的东西属于文档，不属于界面。
 */
@Composable
fun SstvPanel(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val s by controller.sstv.state.collectAsStateWithLifecycle()
    var menuOpen by remember { mutableStateOf(false) }

    val pickImage = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            ctx.contentResolver.openInputStream(uri)?.use { ins ->
                android.graphics.BitmapFactory.decodeStream(ins)?.let { controller.sstv.setImage(it) }
            }
        }
    }

    val micPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) controller.sstv.startRx() }

    val pickWav = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) controller.sstv.decodeWav(uri) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        // ---------------- 画面 ----------------
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(4f / 3f)
                .background(c.bgSunken, RoundedCornerShape(6.dp))
                .border(1.dp, c.borderSubtle, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center
        ) {
            val showRx = s.rxRunning || s.rxMode != null
            val bmp = if (showRx) s.rxImage else s.preview
            if (bmp != null) {
                // Bitmap 是原地更新的，版本号必须参与身份，否则画面停在第一帧
                key(if (showRx) s.rxVersion else s.previewVersion) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize().padding(4.dp)
                    )
                }
            } else {
                Text("—", style = t.hint, color = c.textHint)
            }
            val tag = when {
                s.rxMode != null -> tr("收 {mode}", "mode" to s.rxMode?.label.orEmpty())
                s.image != null -> tr("发 {mode}", "mode" to s.mode.label)
                else -> null
            }
            if (tag != null) {
                Text(
                    tag,
                    style = t.caption,
                    color = c.textPrimary,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(4.dp)
                        .background(c.bgBase.copy(alpha = 0.72f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }

        Spacer(Modifier.height(6.dp))

        // ---------------- 模式 + 进度 ----------------
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                SmallChip(
                    "${s.mode.label} · ${formatDuration(s.mode.imageMs / 1000.0)}",
                    // 持续解码时选的就是"按哪个模式硬解"，监听途中也允许改
                    enabled = !s.txRunning && (!s.rxRunning || s.freeRun)
                ) { menuOpen = true }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    SstvMode.all.forEach { m ->
                        DropdownMenuItem(
                            text = {
                                Row(Modifier.width(220.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        m.label,
                                        style = t.body,
                                        color = if (m == s.mode) c.accentPrimary else c.textPrimary,
                                        modifier = Modifier.width(110.dp)
                                    )
                                    Text(
                                        formatDuration(m.imageMs / 1000.0),
                                        style = t.caption,
                                        color = c.textTertiary
                                    )
                                }
                            },
                            onClick = {
                                menuOpen = false
                                controller.sstv.setMode(m)
                            }
                        )
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            if (s.txRunning) {
                Text("${(s.txProgress * 100).toInt()}%", style = t.caption, color = c.accentPrimary)
            } else if (s.rxMode != null) {
                Text("${s.rxRows}/${s.rxTotal}", style = t.caption, color = c.textTertiary)
            }
        }

        if (s.txRunning || s.rxRunning) {
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(
                progress = { if (s.txRunning) s.txProgress else s.rxProgress },
                modifier = Modifier.fillMaxWidth().height(3.dp),
                color = if (s.txRunning) c.accentPrimary else c.success,
                trackColor = c.borderSubtle
            )
        }

        Spacer(Modifier.height(10.dp))

        // ---------------- 发送 ----------------
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("发送"), color = c.textTertiary, fontSize = 10.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.weight(1f))
            if (state.txEnabled) {
                RouteSwitch(tr("电台"), tr("扬声器"), s.txRoute == SstvRoute.SDR, !s.txRunning) { sdr ->
                    controller.sstv.setTxRoute(if (sdr) SstvRoute.SDR else SstvRoute.SOUND)
                }
            } else {
                // 发射总开关关着：只留扬声器（那不是无线电发射），电台通路整条不显示
                Text(tr("扬声器"), style = t.caption, color = c.textTertiary)
            }
        }
        // 之前开过电台通路、现在总开关关了：落回扬声器，别留一个点下去必然失败的按钮
        if (!state.txEnabled && s.txRoute == SstvRoute.SDR) {
            LaunchedEffect(Unit) { controller.sstv.setTxRoute(SstvRoute.SOUND) }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionChip(tr("选图"), enabled = !s.txRunning) {
                pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
            ActionChip(
                if (s.txRunning) tr("停止") else tr("发射"),
                primary = !s.txRunning,
                danger = s.txRunning,
                enabled = s.image != null || s.txRunning
            ) {
                if (s.txRunning) controller.sstv.stopTx() else controller.sstv.startTx()
            }
            ActionChip(tr("存WAV"), enabled = s.image != null && !s.txRunning && s.busy == null) {
                controller.sstv.exportWav()
            }
        }

        if (s.txRoute == SstvRoute.SOUND) {
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tr("音量"),
                    style = t.caption,
                    color = c.textHint,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.widthIn(min = 32.dp).padding(end = 6.dp)
                )
                VolumeSlider(
                    value = s.spkGain,
                    enabled = !s.txRunning,
                    modifier = Modifier.weight(1f)
                ) { controller.sstv.setSpkGain(it) }
                Spacer(Modifier.width(4.dp))
                Text(
                    "${(s.spkGain * 100).roundToInt()}%",
                    style = t.caption,
                    color = c.textSecondary,
                    modifier = Modifier.width(34.dp)
                )
                SmallChip(if (s.loopback) tr("自环·开") else tr("自环"), enabled = !s.txRunning) {
                    controller.sstv.setLoopback(!s.loopback)
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // ---------------- 接收 ----------------
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("接收"), color = c.textTertiary, fontSize = 10.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.weight(1f))
            RouteSwitch(tr("通道"), tr("麦克风"), s.rxRoute == SstvRoute.SDR, true) { sdr ->
                controller.sstv.setRxRoute(if (sdr) SstvRoute.SDR else SstvRoute.SOUND)
            }
        }
        Spacer(Modifier.height(6.dp))
        // 三个开关各管一件事：认不认 VIS、认不认得出模式、要不要自动存
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallChip(if (s.freeRun) tr("持续解·开") else tr("持续解")) {
                controller.sstv.setFreeRun(!s.freeRun)
            }
            SmallChip(if (s.autoDetect) tr("自动识·开") else tr("自动识")) {
                controller.sstv.setAutoDetect(!s.autoDetect)
            }
            SmallChip(if (s.autoSave) tr("自动存·开") else tr("自动存")) {
                controller.sstv.setAutoSave(!s.autoSave)
            }
        }
        Spacer(Modifier.height(6.dp))
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionChip(
                if (s.rxRunning) tr("停止") else tr("监听"),
                primary = !s.rxRunning,
                enabled = true
            ) {
                if (s.rxRunning) {
                    controller.sstv.stopRx()
                } else if (s.rxRoute == SstvRoute.SOUND &&
                    ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    micPerm.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    controller.sstv.startRx()
                }
            }
            ActionChip(tr("存图"), enabled = s.rxImage != null) { controller.sstv.saveRxImage() }
            ActionChip(tr("解WAV"), enabled = s.busy == null) {
                pickWav.launch(arrayOf("audio/wav", "audio/x-wav", "audio/wave", "*/*"))
            }
        }

        if (s.rxRoute == SstvRoute.SOUND) {
            if (s.rxRunning) {
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        tr("电平"),
                        style = t.caption,
                        color = c.textHint,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.widthIn(min = 32.dp).padding(end = 6.dp)
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(5.dp)
                            .background(c.bgSunken, RoundedCornerShape(3.dp))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(s.rxLevel.coerceIn(0f, 1f))
                                .height(5.dp)
                                .background(
                                    when {
                                        s.micDbfs > -3f -> c.danger
                                        s.micDbfs > -45f -> c.success
                                        else -> c.warning
                                    },
                                    RoundedCornerShape(3.dp)
                                )
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (s.micDbfs <= -119f) trn("静音", "silent") else "${s.micDbfs.roundToInt()}dB",
                        style = t.caption,
                        color = if (s.micDbfs > -3f) c.danger else c.textSecondary,
                        modifier = Modifier.width(44.dp)
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (s.micRate > 0) "${s.micSource} ${s.micRate / 1000}k" else s.micSource,
                    style = t.caption,
                    color = c.textDisabled,
                    modifier = Modifier.weight(1f)
                )
                SmallChip(if (s.rawMic) tr("原始·开") else tr("原始")) { controller.sstv.setRawMic(!s.rawMic) }
                Spacer(Modifier.width(6.dp))
                SmallChip(if (s.recMic) tr("录音·开") else tr("录音")) { controller.sstv.setRecMic(!s.recMic) }
            }
        }

        // ---------------- 动态消息 ----------------
        val msg = s.error ?: s.message ?: s.busy
        if (msg != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                msg,
                style = t.hint,
                color = when {
                    s.error != null -> c.danger
                    s.busy != null -> c.accentPrimary
                    else -> c.success
                }
            )
        }
        Spacer(Modifier.height(16.dp))

        LaunchedEffect(s.message, s.error) {
            if (s.message != null || s.error != null) {
                kotlinx.coroutines.delay(4000)
                controller.sstv.consumeMessage()
            }
        }
    }
}

/** 矮一档的音量条：整行 32dp，不跟按钮抢高度。 */
@Composable
private fun VolumeSlider(
    value: Float,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onChange: (Float) -> Unit
) {
    var local by remember(value) { mutableFloatStateOf(value) }
    Box(modifier = modifier.height(32.dp), contentAlignment = Alignment.Center) {
        Slider(
            value = local,
            onValueChange = {
                local = it
                onChange(it)
            },
            valueRange = 0.2f..1f,
            enabled = enabled,
            onValueChangeFinished = { local = value },
            colors = SliderDefaults.colors(
                thumbColor = SdrTheme.colors.accentPrimary,
                activeTrackColor = SdrTheme.colors.accentPrimary,
                inactiveTrackColor = SdrTheme.colors.borderDefault
            ),
            modifier = Modifier.height(24.dp)
        )
    }
}

/**
 * 两选一的小切换（电台/扬声器、通道/麦克风）。
 *
 * 不用 Material 的 SegmentedButton：它默认 40dp 高、内边距也大，
 * 这一行要塞进 10sp 的标题旁边。命中区仍给满 32dp。
 */
@Composable
private fun RouteSwitch(
    a: String,
    b: String,
    aSelected: Boolean,
    enabled: Boolean,
    onSelect: (Boolean) -> Unit
) {
    val c = SdrTheme.colors
    Row(
        modifier = Modifier
            .height(32.dp)
            .background(c.bgSunken, RoundedCornerShape(6.dp))
            .border(1.dp, c.borderSubtle, RoundedCornerShape(6.dp))
            .padding(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        listOf(a to true, b to false).forEach { (label, isA) ->
            val active = (isA && aSelected) || (!isA && !aSelected)
            Box(
                modifier = Modifier
                    .height(26.dp)
                    .background(
                        if (active) c.accentSubtle else androidx.compose.ui.graphics.Color.Transparent,
                        RoundedCornerShape(4.dp)
                    )
                    .clickable(enabled = enabled) { onSelect(isA) }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    label,
                    fontSize = 11.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = when {
                        !enabled -> c.textDisabled
                        active -> c.accentPrimary
                        else -> c.textSecondary
                    }
                )
            }
        }
    }
}

/**
 * 面板按钮。
 *
 * 不用 Material 的 Button：它的最小高度/内边距与本 App 其它控件对不上，
 * 一行三个就会挤出屏幕。这里统一 36dp 高、可点区 44dp。
 */
@Composable
private fun ActionChip(
    text: String,
    primary: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val c = SdrTheme.colors
    val bg = when {
        !enabled -> c.bgSurface
        danger -> c.dangerBg
        primary -> c.accentSubtle
        else -> c.bgSurfaceRaised
    }
    val fg = when {
        !enabled -> c.textDisabled
        danger -> c.danger
        primary -> c.accentPrimary
        else -> c.textSecondary
    }
    Box(
        modifier = Modifier
            .height(44.dp)
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                // 最小 36dp 而非固定：长翻译折成两行时按钮跟着长高，不被裁掉。
                .heightIn(min = 36.dp)
                .background(bg, RoundedCornerShape(6.dp))
                .border(
                    1.dp,
                    if (enabled) c.borderSubtle else c.borderSubtle.copy(alpha = 0.5f),
                    RoundedCornerShape(6.dp)
                )
                .padding(horizontal = 12.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text,
                color = fg,
                fontSize = 12.sp,
                lineHeight = 14.sp,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Normal
            )
        }
    }
}

/** 28dp 的小开关按钮。 */
@Composable
private fun SmallChip(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    val c = SdrTheme.colors
    Box(
        modifier = Modifier
            .heightIn(min = 28.dp)
            .background(c.bgSurfaceRaised, RoundedCornerShape(5.dp))
            .border(1.dp, c.borderSubtle, RoundedCornerShape(5.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 11.sp,
            color = if (enabled) c.textSecondary else c.textDisabled,
            maxLines = 1,
            softWrap = false
        )
    }
}

private fun formatDuration(sec: Double): String {
    val s = sec.toInt()
    return if (s < 60) "${s}s" else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
}
