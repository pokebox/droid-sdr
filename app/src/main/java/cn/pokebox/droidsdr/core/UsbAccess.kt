package cn.pokebox.droidsdr.core

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * USB 设备的授权与打开。
 *
 * 为什么必须走这条路：Android 不允许 native 直接枚举 /dev/bus/usb，
 * libusb 的常规 open 会失败。唯一可行方式是 Java 层拿到 UsbDeviceConnection，
 * 把它的 fileDescriptor 交给 libusb_wrap_sys_device（libhackrf 内部走这条）。
 *
 * 生命周期很关键：[Handle.connection] 必须一直被持有，一旦被 GC 回收，
 * fd 立即失效，native 侧会开始报 -1 的传输错误。
 */
class UsbAccess(private val context: Context) {

    /** 打开成功的设备。持有 connection 即持有 fd。 */
    class Handle(
        val device: UsbDevice,
        val connection: UsbDeviceConnection
    ) {
        val fd: Int get() = connection.fileDescriptor
    }

    sealed class Failure : Exception() {
        class NoDevice : Failure()
        class PermissionDenied : Failure()
        class OpenFailed : Failure()
    }

    companion object {
        const val ACTION_USB_PERMISSION = "cn.pokebox.droidsdr.USB_PERMISSION"

        /** 已知 SDR 厂商 ID。HackRF = 0x1d50，RTL-SDR = 0x0bda，Airspy = 0x1d50/0x03eb。 */
        private val KNOWN_VIDS = setOf(0x1d50, 0x0bda, 0x1d50, 0x03eb, 0x0456)
    }

    private val manager: UsbManager =
        context.getSystemService(Context.USB_SERVICE) as UsbManager

    /** 列出当前插着的、看起来像 SDR 的设备。 */
    fun findDevices(): List<UsbDevice> =
        manager.deviceList.values.filter { it.vendorId in KNOWN_VIDS }

    /**
     * 申请权限并打开设备。挂起直到用户回应系统对话框。
     *
     * 注意 `RECEIVER_NOT_EXPORTED`：Android 13+ 注册非系统广播必须显式声明，
     * 否则运行期抛 SecurityException；而 USB 权限广播是系统发的，
     * 用 NOT_EXPORTED 仍能收到（它来自系统而非第三方应用）。
     */
    suspend fun requestAndOpen(device: UsbDevice): Result<Handle> =
        suspendCancellableCoroutine { cont ->
            if (manager.hasPermission(device)) {
                val conn = manager.openDevice(device)
                cont.resume(
                    if (conn != null) Result.success(Handle(device, conn))
                    else Result.failure(Failure.OpenFailed())
                )
                return@suspendCancellableCoroutine
            }

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    if (intent.action != ACTION_USB_PERMISSION) { return }
                    runCatching { ctx.unregisterReceiver(this) }

                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (!granted) {
                        cont.resume(Result.failure(Failure.PermissionDenied()))
                        return
                    }
                    val conn = manager.openDevice(device)
                    cont.resume(
                        if (conn != null) Result.success(Handle(device, conn))
                        else Result.failure(Failure.OpenFailed())
                    )
                }
            }

            val filter = IntentFilter(ACTION_USB_PERMISSION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter)
            }

            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_MUTABLE
            } else 0
            val pi = PendingIntent.getBroadcast(
                context, 0, Intent(ACTION_USB_PERMISSION).setPackage(context.packageName), flags
            )
            manager.requestPermission(device, pi)

            cont.invokeOnCancellation { runCatching { context.unregisterReceiver(receiver) } }
        }
}
