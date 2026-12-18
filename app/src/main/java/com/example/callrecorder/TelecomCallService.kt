package com.example.callrecorder

import android.content.Intent
import android.telecom.Call
import android.telecom.InCallService

/**
 * Detects calls using Android's InCallService API — the same mechanism real
 * call-recording and call-screening apps use. This is a more direct,
 * telecom-level signal than TelephonyManager's PhoneStateListener, which in
 * testing proved unreliable on this device (it reported a call lasting under
 * a second for a call that actually lasted 30+ seconds).
 *
 * The system binds this service automatically once it's declared correctly
 * in the manifest — the app doesn't need to become the default phone/dialer
 * app for this to work.
 */
class TelecomCallService : InCallService() {

    private val callCallback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            AppLogger.log(this@TelecomCallService, "TelecomCallService call state changed: $state")
            when (state) {
                Call.STATE_ACTIVE -> sendToRecorder(CallRecordingService.ACTION_START)
                Call.STATE_DISCONNECTED -> sendToRecorder(CallRecordingService.ACTION_CALL_ENDED)
            }
        }
    }

    override fun onCallAdded(call: Call) {
        AppLogger.log(this, "TelecomCallService: call added, initial state ${call.state}")
        call.registerCallback(callCallback)
        // Some calls may already be active by the time we're notified.
        if (call.state == Call.STATE_ACTIVE) {
            sendToRecorder(CallRecordingService.ACTION_START)
        }
    }

    override fun onCallRemoved(call: Call) {
        AppLogger.log(this, "TelecomCallService: call removed")
        call.unregisterCallback(callCallback)
        sendToRecorder(CallRecordingService.ACTION_CALL_ENDED)
    }

    private fun sendToRecorder(action: String) {
        try {
            val intent = Intent(this, CallRecordingService::class.java)
            intent.action = action
            startService(intent)
        } catch (e: Exception) {
            AppLogger.log(this, "TelecomCallService failed to forward $action: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
