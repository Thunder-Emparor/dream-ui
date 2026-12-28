package com.dream.ui

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.util.concurrent.Executors

/**
 * Quick Settings Panel tile ("Dream UI" / Keep applying):
 *  - Tap: toggles GuardService ON/OFF; when turning ON, boosts Shizuku
 *    persistence & cancels ThemeManager reset jobs (or requests Shizuku permission).
 */
class GuardTileService : TileService() {

    private val io = Executors.newSingleThreadExecutor()

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val enabling = !GuardService.isEnabled(this)
        GuardService.setEnabled(this, enabling)

        if (enabling) {
            GuardService.start(this)
            if (ShizukuShell.state(this) == ShizukuState.PERMISSION_REQUIRED) {
                ShizukuShell.requestPermission()
            } else {
                io.execute { ThemeApplier.boostAndSuppress(applicationContext) }
            }
        } else {
            stopService(Intent(this, GuardService::class.java))
        }
        refreshTile()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val enabled = GuardService.isEnabled(this)
        val shizukuOk = ShizukuShell.state(this) == ShizukuState.READY
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (enabled) "Keep applying" else "Dream UI"
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                !enabled -> "Off"
                shizukuOk -> "Guard + Shizuku"
                else -> "Guard only"
            }
        }
        tile.updateTile()
    }
}
