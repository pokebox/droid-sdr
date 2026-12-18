package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.tr

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * 安装包身份自校验。
 *
 * 目标只有一个：**阻止改包重签**（换包名、换应用名、改署名后二次分发）。
 * 任何改动都要重新签名，而签名私钥只有发布者持有——所以签名比对是这类篡改
 * 唯一可靠的判据，包名比对只是把最常见的改法单独报出来。
 *
 * 边界：这是静态自检，能被逆向者 patch 掉。其价值是把"改一行 AndroidManifest
 * 就能发一个换皮包"抬到"要定位并改动校验逻辑"，不是不可绕过。
 * 需要更强保证时应改成服务端校验或 Play Integrity，本项目不涉及。
 */
object Integrity {

    /** 唯一合法的包名。改这里等于换发行身份，签名比对仍会兜底。 */
    const val PACKAGE = "cn.pokebox.droidsdr"

    /**
     * 发布证书的 SHA-256 指纹（与 `keytool -list -v` 输出一致）。
     *
     * 换 keystore 时必须同步改这里，否则正版包也会被拦下。
     */
    private const val CERT_SHA256 =
        "3D:49:72:D8:4B:AC:EF:6C:2B:BC:7F:B4:5A:D2:6E:EE:39:95:FC:B1:7D:59:3B:B8:35:55:DD:1F:86:D4:F4:88"

    /** 校验结论。null 表示通过。 */
    fun violation(ctx: Context): String? {
        val actual = ctx.packageName
        if (actual != PACKAGE) {
            return tr("应用包名已被修改：{actual}\n本应用仅以 {pkg} 分发。", "actual" to actual, "pkg" to PACKAGE)
        }
        val digest = signingSha256(ctx)
            ?: return tr("无法读取签名信息，安装包可能已损坏。")
        if (!digest.equals(CERT_SHA256, ignoreCase = true)) {
            return tr("签名证书与发布版本不一致。\n本应用仅支持官方签名包，改包重签的版本无法运行。")
        }
        return null
    }

    /** 当前安装包的签名证书 SHA-256（冒号分隔大写十六进制）。 */
    private fun signingSha256(ctx: Context): String? = runCatching {
        val pm = ctx.packageManager
        val bytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES)
                .signatures?.firstOrNull()?.toByteArray()
        } ?: return null

        MessageDigest.getInstance("SHA-256").digest(bytes)
            // 显式 & 0xFF：Byte 是有符号的，交给格式化器容易在负值上出意料之外的结果
            .joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
    }.getOrNull()
}
