package com.quickmsg.app.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

class AutoSendTileService : TileService() {

    override fun onStartListening() {
        updateTile()
    }

    override fun onClick() {
        if (MessageSender.isAccessibilityServiceEnabled(this)) {
            // Pause so payment apps that block accessibility can run.
            val paused = WhatsAppAccessibilityService.pauseAutoSend()
            Toast.makeText(
                this,
                if (paused) "Auto-send paused — payment apps will work now"
                else "Auto-send is already off",
                Toast.LENGTH_LONG
            ).show()
        } else {
            // Apps cannot enable accessibility; send the user to Settings.
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (Build.VERSION.SDK_INT >= 34) {
                val pending = PendingIntent.getActivity(
                    this, 0, intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(intent)
            }
        }
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val enabled = MessageSender.isAccessibilityServiceEnabled(this)
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = if (enabled) "On" else "Paused"
        tile.updateTile()
    }
}
