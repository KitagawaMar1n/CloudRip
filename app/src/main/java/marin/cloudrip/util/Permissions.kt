package marin.cloudrip.util

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * 运行时权限状态的统一查询入口（欢迎引导页「权限准备」、设置页、下载兜底都从这里取）。
 *
 * - 通知：Android 13+ 才有 POST_NOTIFICATIONS 运行时权限，低版本只看通知总开关；
 * - 存储：Android 10+ 不需要存储权限，只有 Android 9- 需要 WRITE_EXTERNAL_STORAGE；
 * - 后台运行：忽略电池优化白名单（API 23+ 恒可用），加入后息屏/后台不易被系统冻结。
 */
object Permissions {

    fun notificationsEnabled(context: Context): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled()

    fun canRequestNotifications(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED

    /** 只有 Android 9- 保存到公共目录才需要存储权限 */
    fun storagePermissionRequired(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    fun storageGranted(context: Context): Boolean =
        !storagePermissionRequired() ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    /** 是否已加入「忽略电池优化」白名单（查询失败时按已加入处理，避免反复打扰） */
    fun batteryOptimizationIgnored(context: Context): Boolean {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return power.isIgnoringBatteryOptimizations(context.packageName)
    }

    /** 请求忽略电池优化；部分 ROM 不支持直接弹窗时回退到应用详情页 */
    fun requestIgnoreBatteryOptimizations(context: Context) {
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val fallback = Intent(
            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(direct) }.isSuccess) return
        if (runCatching { context.startActivity(fallback) }.isSuccess) return
        openAppDetails(context)
    }

    /** 打开本应用的通知设置页（13+ 已授权但被关、或低版本总开关被关时用） */
    fun openNotificationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(intent) }.isSuccess) return
        openAppDetails(context)
    }

    /** 打开系统「应用信息」页（权限被永久拒绝后手动开启） */
    fun openAppDetails(context: Context) {
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}