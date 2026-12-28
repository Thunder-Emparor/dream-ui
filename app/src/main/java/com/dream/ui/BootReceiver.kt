package com.dream.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.Executors

/**
 * Restarts GuardService on boot (when enabled) on all devices and re-applies
 * Shizuku persistence + reset-job suppression when Shizuku is running.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return

        val appCtx = context.applicationContext
        if (GuardService.isEnabled(appCtx)) {
            GuardService.start(appCtx)
        }
        val pending = goAsync()
        val io = Executors.newSingleThreadExecutor()
        io.execute {
            try {
                ThemeApplier.boostAndSuppress(appCtx)
            } finally {
                pending.finish()
                io.shutdown()
            }
        }
    }
}
