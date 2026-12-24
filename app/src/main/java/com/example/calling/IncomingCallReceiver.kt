package com.example.calling

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import android.util.Log

/**
 * Listens for incoming cellular phone calls and dispatches them to MayaCallManager
 * for spoken caller announcements and optional AI Auto-Answer & Talk.
 */
class IncomingCallReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "IncomingCallReceiver"
    }

    @Suppress("DEPRECATION")
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)

        Log.d(TAG, "PHONE_STATE changed: $state")
        MayaCallManager.init(context.applicationContext)

        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                MayaCallManager.onIncomingCallRinging(context.applicationContext, incomingNumber)
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                MayaCallManager.onCallOffHook(context.applicationContext)
            }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                MayaCallManager.onCallEnded(context.applicationContext)
            }
        }
    }
}
