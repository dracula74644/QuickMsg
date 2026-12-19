package com.quickmsg.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build

/**
 * Result of a session install. Android first asks the user to confirm (PENDING_USER_ACTION: show its
 * screen); on failure fall back to the old installer screen so an update is never stuck.
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                if (confirm != null) runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { AppUpdates.installWithViewer(context) }
            }
            PackageInstaller.STATUS_SUCCESS -> { /* installed */ }
            PackageInstaller.STATUS_FAILURE_ABORTED -> { /* user cancelled */ }
            else -> AppUpdates.installWithViewer(context)
        }
    }
}
