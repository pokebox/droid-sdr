package cn.pokebox.droidsdr.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.pokebox.droidsdr.BuildConfig
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import cn.pokebox.droidsdr.core.i18n.tr

/**
 * 应用内许可证页面。
 *
 * 内容分三层：本应用许可（GPL-3.0）、第三方组件清单、各许可全文。
 * 全文取自 assets/licenses/，与仓库根目录的 LICENSE 保持一致。
 */
@Composable
fun LicenseScreen(onDismiss: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var reading by remember { mutableStateOf<LicenseDoc?>(null) }

    Dialog(
        onDismissRequest = {
            if (reading != null) reading = null else onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = c.bgBase) {
            val doc = reading
            Column(Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .padding(start = 4.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (doc != null) {
                        IconButton(onClick = { reading = null }) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = tr("返回"),
                                tint = c.textSecondary
                            )
                        }
                    } else {
                        Spacer(Modifier.width(12.dp))
                    }
                    Text(
                        text = doc?.let { if (it.note.isEmpty()) it.title else "${it.title} · ${it.note}" } ?: tr("许可证"),
                        style = t.title,
                        color = c.textPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = tr("关闭"), tint = c.textSecondary)
                    }
                }
                if (doc != null) {
                    LicenseDocView(doc)
                } else {
                    LicenseList(onOpen = { reading = it })
                }
            }
        }
    }
}

private data class LicenseDoc(val id: String, val title: String, val asset: String, val note: String)

private val DOC_APP = LicenseDoc("app", "GNU GPL v3.0", "licenses/LICENSE", "droidSDR")
private val DOC_GPL3 = LicenseDoc("gpl3", "GNU GPL v3.0", "licenses/GPL-3.0.txt", "SDR++ DSP")
private val DOC_GPL2 = LicenseDoc("gpl2", "GNU GPL v2.0", "licenses/GPL-2.0.txt", "libhackrf · libmirisdr · rtl-sdr")
private val DOC_LGPL21 = LicenseDoc("lgpl21", "GNU LGPL v2.1", "licenses/LGPL-2.1.txt", "libusb")
private val DOC_BSD3 = LicenseDoc("bsd3", "BSD 3-Clause", "licenses/BSD-3-Clause.txt", "dump1090")
private val DOC_BSD2 = LicenseDoc("bsd2", "BSD 2-Clause", "licenses/BSD-2-Clause.txt", "Leaflet")
private val DOC_APACHE get() = LicenseDoc("apache2", "Apache License 2.0", "licenses/Apache-2.0.txt", tr("SSTVEncoder2（参考资料）"))

private val LICENSE_DOCS: List<LicenseDoc> get() = listOf(DOC_GPL3, DOC_GPL2, DOC_LGPL21, DOC_BSD3, DOC_BSD2, DOC_APACHE)

private data class ThirdParty(val name: String, val license: String, val note: String, val doc: LicenseDoc?)

private val THIRD_PARTY: List<ThirdParty> get() = listOf(
    ThirdParty(
        "dump1090", "BSD-3-Clause",
        tr("ADS-B 解调与解码派生（adsb_demod.cpp、AdsbDecoder.kt）"), DOC_BSD3
    ),
    ThirdParty(
        "SDR++ DSP / RDS", "GPL-3.0",
        tr("派生自 SDR++，部分文件有修改；VOLK 内核以标量实现替代"), DOC_GPL3
    ),
    ThirdParty(
        "libhackrf", "GPL-2.0-or-later",
        tr("HackRF 驱动（AlexandreRouma/hackrf 分支，含 hackrf_open_by_fd）"), DOC_GPL2
    ),
    ThirdParty(
        "libusb 1.0.27", "LGPL-2.1-or-later",
        tr("USB 设备访问"), DOC_LGPL21
    ),
    ThirdParty(
        "libmirisdr-4", "GPL-2.0-or-later",
        tr("RSP1 / MSi2500 驱动（含 mirisdr_open_fd）"), DOC_GPL2
    ),
    ThirdParty(
        "rtl-sdr 2.0.2", "GPL-2.0-or-later",
        tr("RTL-SDR 驱动（含 rtlsdr_open_fd）"), DOC_GPL2
    ),
    ThirdParty(
        "libiio", "LGPL-2.1-or-later",
        tr("PlutoSDR 的 IIO-over-USB（iiod）协议参考；未链接、未复制其代码"), DOC_LGPL21
    ),
    ThirdParty(
        "Leaflet 1.9.4", "BSD-2-Clause",
        tr("内置网页控制台地图"), DOC_BSD2
    ),
    ThirdParty(
        tr("高德 3D 地图 SDK"), tr("专有许可（非 GPL）"),
        tr("不在本仓库中；由使用者自行获取，遵循高德开发者许可"), null
    ),
    ThirdParty(
        "tar1090-db", tr("数据来源"),
        tr("离线机型库与航司库"), null
    ),
)

private const val APP_NOTICE =
    "This program is free software: you can redistribute it and/or modify it under the terms of the " +
        "GNU General Public License as published by the Free Software Foundation, version 3 of the " +
        "License.\n\n" +
        "This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; " +
        "without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. " +
        "See the GNU General Public License for more details."

@Composable
private fun LicenseList(onOpen: (LicenseDoc) -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item { AppLicenseCard(onOpen = { onOpen(DOC_APP) }) }
        item { SectionLabel(tr("第三方组件")) }
        items(THIRD_PARTY) { comp ->
            LicenseRow(
                title = comp.name,
                subtitle = comp.note,
                badge = comp.license,
                clickable = comp.doc != null,
                onClick = { comp.doc?.let(onOpen) }
            )
        }
        item { SectionLabel(tr("许可全文")) }
        items(LICENSE_DOCS) { doc ->
            LicenseRow(
                title = doc.title,
                subtitle = doc.note,
                badge = tr("查看"),
                clickable = true,
                onClick = { onOpen(doc) }
            )
        }
    }
}

@Composable
private fun AppLicenseCard(onOpen: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Surface(
        color = c.bgSurface,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp)) {
            Text("droidSDR", style = t.title, color = c.textPrimary)
            Spacer(Modifier.height(4.dp))
            Text(
                tr("版本 {ver} ({code})", "ver" to BuildConfig.VERSION_NAME, "code" to BuildConfig.VERSION_CODE),
                style = t.label,
                color = c.textSecondary
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "GNU General Public License v3.0",
                style = t.bodyMedium,
                color = c.accentPrimary
            )
            Spacer(Modifier.height(8.dp))
            Text(APP_NOTICE, style = t.caption, color = c.textSecondary, lineHeight = 18.sp)
            Spacer(Modifier.height(4.dp))
            Text(
                tr("查看 GPL-3.0 全文"),
                style = t.label.copy(fontWeight = FontWeight.SemiBold),
                color = c.accentPrimary,
                modifier = Modifier
                    .clickable(onClickLabel = tr("查看 GNU GPL v3.0 全文"), onClick = onOpen)
                    .padding(vertical = 6.dp)
            )
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = SdrTheme.type.sectionHeader,
        color = SdrTheme.colors.accentPrimary,
        modifier = Modifier.padding(top = 10.dp, start = 2.dp, bottom = 2.dp)
    )
}

@Composable
private fun LicenseRow(
    title: String,
    subtitle: String,
    badge: String,
    clickable: Boolean,
    onClick: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.bgSurface, RoundedCornerShape(10.dp))
            .clickable(enabled = clickable, onClickLabel = tr("查看许可全文"), onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = t.bodyMedium, color = c.textPrimary)
            if (subtitle.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, style = t.caption, color = c.textHint)
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(
            badge,
            style = t.label,
            color = if (clickable) c.accentPrimary else c.textSecondary
        )
    }
}

@Composable
private fun LicenseDocView(doc: LicenseDoc) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    // 许可原文按 70 列硬换行；手机上合并段内换行再按屏宽重排，避免每行断成两截。
    val paragraphs = remember(doc.id) {
        readAsset(ctx, doc.asset)
            .split(Regex("\n\\s*\n"))
            .map { block ->
                block.lines().joinToString(" ") { it.trim() }.replace(Regex("\\s+"), " ")
            }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp)
    ) {
        items(paragraphs) { p ->
            Text(
                p,
                style = t.caption.copy(fontSize = 12.sp, lineHeight = 19.sp),
                color = c.textSecondary
            )
            Spacer(Modifier.height(10.dp))
        }
    }
}

private fun readAsset(ctx: Context, path: String): String =
    runCatching {
        ctx.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrElse { tr("无法读取许可文本（{path}）：{err}", "path" to path, "err" to (it.message ?: it.javaClass.simpleName)) }
