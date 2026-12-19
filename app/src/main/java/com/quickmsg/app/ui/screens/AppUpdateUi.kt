package com.quickmsg.app.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.quickmsg.app.service.AppUpdates
import com.quickmsg.app.service.UpdatePhase

private fun Context.activity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
    return null
}

@Composable
fun UpdateBanner() {
    val status by AppUpdates.status.collectAsState()
    val context = LocalContext.current
    var message by remember { mutableStateOf<String?>(null) }
    when (status.phase) {
        UpdatePhase.AVAILABLE -> Banner(status.message) {
            TextButton(onClick = { AppUpdates.checkNow(context) }) { Text("Download") }
        }
        UpdatePhase.DOWNLOADING -> Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
            Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(status.message)
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(progress = { status.percent / 100f }, modifier = Modifier.fillMaxWidth())
            }
        }
        UpdatePhase.READY -> Banner(status.message) {
            TextButton(onClick = { context.activity()?.let { message = AppUpdates.install(it) } }) { Text("Install") }
        }
        else -> {}
    }
    message?.let { msg ->
        Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
            Text(msg, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
        }
    }
}

@Composable
private fun Banner(text: String, action: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f))
            action()
        }
    }
}

@Composable
fun UpdateSettings() {
    val context = LocalContext.current
    val status by AppUpdates.status.collectAsState()
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
    var automatic by remember { mutableStateOf(AppUpdates.isAutomatic(context)) }
    var installMessage by remember { mutableStateOf<String?>(null) }

    Text("App updates", style = MaterialTheme.typography.titleSmall)
    Text("Installed version: $version", style = MaterialTheme.typography.bodySmall)

    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Automatic updates")
            Text("Check and download new versions in the background. Installation always asks you.",
                style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = automatic, onCheckedChange = {
            automatic = it
            AppUpdates.setAutomatic(context, it)
        })
    }

    val busy = status.phase == UpdatePhase.CHECKING || status.phase == UpdatePhase.DOWNLOADING
    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(),
        onClick = { AppUpdates.checkNow(context) }) {
        Text(when (status.phase) {
            UpdatePhase.CHECKING -> "Checking…"
            UpdatePhase.DOWNLOADING -> "Downloading… ${status.percent}%"
            else -> "Check for updates"
        })
    }

    if (status.phase == UpdatePhase.READY) {
        Button(modifier = Modifier.fillMaxWidth(),
            onClick = { context.activity()?.let { installMessage = AppUpdates.install(it) } }) {
            Text("Install now")
        }
    }

    val line = installMessage ?: status.message.takeIf { it.isNotBlank() }
    line?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    Spacer(Modifier.height(24.dp))
}
