package com.quickmsg.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Runs once after this app is updated. App storage (widgets, history, settings) is kept by Android
 * across an update installed over the app, so this only clears the "ready" file/notice and
 * reschedules the hourly check.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        AppUpdates.notifyUpdated(app)
        UpdateJob.schedule(app)
    }
}
