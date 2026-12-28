package com.dream.ui

import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

/**
 * Sticky foreground guard service (`:guard` process, directBootAware).
 * Aborts `miui.intent.action.CHECK_THEME_UPDATE` and `CHECK_TIME_UP` at priority 1000
 * and re-applies Shizuku persistence + reset-job suppression whenever Shizuku connects.
 */
class GuardService : Service() {

    private var registered = false
    private val io = Executors.newSingleThreadExecutor()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            if (action == ACTION_CHECK_THEME_UPDATE || action == ACTION_CHECK_TIME_UP) {
                try {
                    abortBroadcast()
                    LogUtil.aborted(this@GuardService, "Aborted: $action")
                } catch (e: RuntimeException) {
                    LogUtil.failed(this@GuardService, e.message ?: e.toString())
                }
            }
        }
    }

    private val shizukuListener = Shizuku.OnBinderReceivedListener {
        io.execute { ThemeApplier.boostAndSuppress(applicationContext) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DreamApp.ensureNotificationChannel(this)

        val notif = Notification.Builder(this, DreamApp.CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_qs_brush)
            .setContentTitle(getString(R.string.notification_service_title))
            .setContentText(getString(R.string.notification_service_desc))
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        if (!registered) {
            val filter = IntentFilter().apply {
                addAction(ACTION_CHECK_THEME_UPDATE)
                addAction(ACTION_CHECK_TIME_UP)
                addAction(Intent.ACTION_TIME_TICK)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                priority = 1000
            }
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    registerReceiver(receiver, filter)
                }
                registered = true
                LogUtil.info(this, "Guard receiver registered (priority 1000)")
            } catch (e: Exception) {
                LogUtil.failed(this, "registerReceiver failed: ${e.message}")
            }
        }

        runCatching { Shizuku.addBinderReceivedListenerSticky(shizukuListener) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        runCatching { Shizuku.removeBinderReceivedListener(shizukuListener) }
        if (registered) {
            runCatching { unregisterReceiver(receiver) }
            registered = false
        }
        io.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val NOTIF_ID = 1001
        const val ACTION_CHECK_THEME_UPDATE = "miui.intent.action.CHECK_THEME_UPDATE"
        const val ACTION_CHECK_TIME_UP = "miui.intent.action.CHECK_TIME_UP"

        /** Device-protected storage works both before and after unlock on all Android 8+ phones. */
        fun prefs(context: Context): SharedPreferences =
            context.createDeviceProtectedStorageContext()
                .getSharedPreferences("prefs", Context.MODE_PRIVATE)

        fun isEnabled(context: Context): Boolean = prefs(context).getBoolean("guard_enabled", true)

        fun setEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean("guard_enabled", enabled).apply()
        }

        fun start(context: Context) {
            setEnabled(context, true)
            runCatching {
                context.startForegroundService(Intent(context, GuardService::class.java))
            }.onFailure {
                LogUtil.failed(context, "GuardService.start failed: ${it.message}")
            }
        }
    }
}
