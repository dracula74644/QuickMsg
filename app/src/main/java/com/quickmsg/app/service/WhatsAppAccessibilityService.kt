package com.quickmsg.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WhatsAppAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val retryCount = AtomicInteger(0)

    companion object {
        val pendingSend = AtomicBoolean(false)
        private const val WHATSAPP_PACKAGE = "com.whatsapp"
        private const val MAX_RETRIES = 30

        @Volatile
        private var instance: WhatsAppAccessibilityService? = null

        // Turns the service off from within the app (disableSelf is the only
        // way an app can do this; re-enabling needs the system Settings toggle).
        // Used to clear the enabled-service list so payment apps like Paytm,
        // which block when any accessibility service is on, can run.
        fun pauseAutoSend(): Boolean {
            val svc = instance ?: return false
            pendingSend.set(false)
            svc.disableSelf()
            return true
        }
    }

    override fun onServiceConnected() {
        instance = this
        val info = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            packageNames = arrayOf(WHATSAPP_PACKAGE)
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 100
            flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        serviceInfo = info
        AccessibilityAlerts.check(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        pendingSend.set(false)
        retryCount.set(0)
        handler.removeCallbacksAndMessages(null)
        if (instance === this) instance = null
        AccessibilityAlerts.check(this)
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!pendingSend.get()) return
        if (event?.packageName != WHATSAPP_PACKAGE) return

        val rootNode = rootInActiveWindow ?: return

        // Check if we're on the actual conversation screen (has text input field)
        val textInput = rootNode.findAccessibilityNodeInfosByViewId(
            "com.whatsapp:id/entry"
        )
        val textInputAlt = rootNode.findAccessibilityNodeInfosByViewId(
            "com.whatsapp:id/text_entry_box"
        )

        val isConversationScreen = textInput.isNotEmpty() || textInputAlt.isNotEmpty()

        if (!isConversationScreen) {
            // Still loading/searching — wait for conversation to open
            if (retryCount.incrementAndGet() > MAX_RETRIES) {
                pendingSend.set(false)
                retryCount.set(0)
            }
            return
        }

        if (findAndClickSend(rootNode)) {
            pendingSend.set(false)
            retryCount.set(0)
            handler.postDelayed({
                performGlobalAction(GLOBAL_ACTION_BACK)
                handler.postDelayed({
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }, 150)
            }, 300)
        }
    }

    private fun findAndClickSend(root: AccessibilityNodeInfo): Boolean {
        val sendButtons = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/send")
        for (button in sendButtons) {
            if (button.isEnabled && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
        }

        return findNodeByContentDescription(root, "Send")
    }

    private fun findNodeByContentDescription(
        node: AccessibilityNodeInfo,
        description: String
    ): Boolean {
        if (node.contentDescription?.toString()?.equals(description, ignoreCase = true) == true) {
            if (node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findNodeByContentDescription(child, description)) return true
        }
        return false
    }

    override fun onInterrupt() {}
}
