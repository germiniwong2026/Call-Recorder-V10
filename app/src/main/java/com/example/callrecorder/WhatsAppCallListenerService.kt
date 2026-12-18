package com.example.callrecorder

import android.app.Notification
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Detects WhatsApp calls by watching for WhatsApp's own ongoing-call
 * notification — there is no official Android API for this, since WhatsApp
 * calls are just internet audio, invisible to TelephonyManager.
 *
 * WhatsApp (and WhatsApp Business) post a notification with
 * category == CATEGORY_CALL while a call is ringing or active. This service
 * starts recording when that notification appears and stops when it's
 * removed (call ended/declined).
 *
 * WhatsApp appears to swap between a "ringing" notification and a separate
 * "connected" notification as a call is answered — meaning the ringing one
 * gets removed right as the real call is starting, not ending. To avoid
 * mistaking that swap for a hang-up, a removal only triggers "call ended"
 * after a short grace period (END_GRACE_PERIOD_MS) with no new matching
 * notification appearing in the meantime.
 *
 * LIMITATIONS, please read:
 *  - This is a heuristic based on WhatsApp's current notification behavior,
 *    not a stable, documented API. If WhatsApp changes this in a future
 *    update, detection may silently stop working until this code is updated.
 *  - It may start recording a couple of seconds before the call is actually
 *    answered (while it's still ringing), since the notification appears
 *    for both ringing and active calls.
 *  - This only controls WHEN recording starts/stops. The actual audio is
 *    still captured from your phone's microphone (see CallRecordingService),
 *    same as a regular call — not a direct tap into WhatsApp's audio stream.
 *
 * REQUIRES "Notification access" to be turned on manually in Settings —
 * Android does not allow this permission to be requested via a normal popup,
 * because it lets an app see the content of all your notifications. Only
 * grant this if you understand and accept that.
 */
class WhatsAppCallListenerService : NotificationListenerService() {

    private val whatsAppPackages = setOf("com.whatsapp", "com.whatsapp.w4b")

    private val graceHandler = Handler(Looper.getMainLooper())
    private var pendingEndRunnable: Runnable? = null

    companion object {
        private const val END_GRACE_PERIOD_MS = 4_000L
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in whatsAppPackages) return
        if (!isCallNotification(sbn.notification)) return

        AppLogger.log(this, "WhatsApp call notification posted")

        // A new matching notification appeared — this is very likely the
        // "ringing -> connected" swap, not a fresh call. Cancel any pending
        // "call ended" so we don't cut off a call that's actually continuing.
        pendingEndRunnable?.let { graceHandler.removeCallbacks(it) }
        pendingEndRunnable = null

        val intent = Intent(this, CallRecordingService::class.java)
        intent.action = CallRecordingService.ACTION_START
        startService(intent)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName !in whatsAppPackages) return
        if (!isCallNotification(sbn.notification)) return

        AppLogger.log(this, "WhatsApp call notification removed — waiting ${END_GRACE_PERIOD_MS}ms before treating as call end")

        pendingEndRunnable?.let { graceHandler.removeCallbacks(it) }
        val runnable = Runnable {
            pendingEndRunnable = null
            AppLogger.log(this, "Grace period elapsed with no new WhatsApp call notification — ending")
            val intent = Intent(this, CallRecordingService::class.java)
            intent.action = CallRecordingService.ACTION_CALL_ENDED
            startService(intent)
        }
        pendingEndRunnable = runnable
        graceHandler.postDelayed(runnable, END_GRACE_PERIOD_MS)
    }

    private fun isCallNotification(notification: Notification): Boolean {
        return notification.category == Notification.CATEGORY_CALL
    }
}
