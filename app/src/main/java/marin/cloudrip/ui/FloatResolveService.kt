package marin.cloudrip.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.compose.runtime.mutableStateOf
import marin.cloudrip.R

/**
 * 悬浮窗速析：在其他应用里复制链接后，点一下屏幕边缘的悬浮球，
 * 就直接把剪贴板内容通过深链 `cloudrip://resolve?text=...` 交给 CloudRip 解析。
 * 需要「显示在其他应用上层」权限；以 dataSync 前台服务保活。
 */
class FloatResolveService : Service() {

    private var wm: WindowManager? = null
    private var ball: View? = null
    private var params: WindowManager.LayoutParams? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundCompat()
        showBall()
        running.value = true
    }

    override fun onDestroy() {
        running.value = false
        runCatching { ball?.let { wm?.removeView(it) } }
        ball = null
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, g("悬浮窗速析", "Quick Resolve"), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(this)
        }
        val n = builder
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(g("CloudRip 悬浮窗速析已开启", "CloudRip Quick Resolve is on"))
            .setContentText(g("点悬浮球即可解析剪贴板里的链接", "Tap the floating ball to resolve clipboard links"))
            .setOngoing(true)
            .build()
        startForeground(9001, n)
    }

    private fun showBall() {
        val ctx = this
        val size = dp(52)
        val tv = TextView(ctx).apply {
            text = "⤓"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#006A6A"))
                setStroke(dp(2), Color.parseColor("#80008080"))
            }
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val p = WindowManager.LayoutParams(
            size, size, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
            y = dp(240)
        }
        tv.setOnTouchListener(object : View.OnTouchListener {
            var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
            override fun onTouch(v: View?, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y; moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX; val dy = e.rawY - downY
                        if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) moved = true
                        p.x = (startX - dx.toInt()).coerceAtLeast(0)
                        p.y = (startY + dy.toInt()).coerceAtLeast(0)
                        runCatching { wm?.updateViewLayout(v, p) }
                    }
                    MotionEvent.ACTION_UP -> if (!moved) doParse()
                }
                return true
            }
        })
        val w = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = w
        params = p
        ball = tv
        runCatching { w.addView(tv, p) }
    }

    private fun doParse() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        val target = Uri.parse("cloudrip://resolve").buildUpon()
            .appendQueryParameter("text", text.ifBlank { g("请先复制要解析的链接", "Please copy a link to resolve first") })
            .build()
        val i = Intent(Intent.ACTION_VIEW, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { startActivity(i) }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val CHANNEL = "cloudrip_float"
        private const val PREFS = "cloudrip_settings"
        private const val KEY_ENABLED = "float_resolve_enabled"
        val running = mutableStateOf(false)

        fun canOverlay(ctx: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx)

        fun isEnabled(ctx: Context): Boolean =
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

        private fun setEnabledPref(ctx: Context, on: Boolean) {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, on).apply()
        }

        fun start(ctx: Context) {
            setEnabledPref(ctx, true)
            runCatching {
                androidx.core.content.ContextCompat.startForegroundService(ctx, Intent(ctx, FloatResolveService::class.java))
            }
        }

        fun stop(ctx: Context) {
            setEnabledPref(ctx, false)
            runCatching { ctx.stopService(Intent(ctx, FloatResolveService::class.java)) }
        }

        /** 应用启动时恢复上次开启的悬浮球（需要仍有悬浮窗权限） */
        fun resumeIfEnabled(ctx: Context) {
            if (!isEnabled(ctx) || running.value || !canOverlay(ctx)) return
            runCatching {
                androidx.core.content.ContextCompat.startForegroundService(ctx, Intent(ctx, FloatResolveService::class.java))
            }
        }
    }
}