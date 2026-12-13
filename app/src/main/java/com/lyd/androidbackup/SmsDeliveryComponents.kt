package com.lyd.androidbackup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.provider.Telephony
import android.telephony.SmsManager
import android.util.Log
import android.net.Uri
import android.content.BroadcastReceiver
import android.content.Context

class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        val address = messages.firstOrNull()?.originatingAddress ?: return
        val body = messages.joinToString(separator = "") { it.messageBody.orEmpty() }
        val timestamp = messages.minOfOrNull { it.timestampMillis } ?: System.currentTimeMillis()
        try {
            val threadId = Telephony.Threads.getOrCreateThreadId(context, address)
            val values = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.DATE, timestamp)
                put(Telephony.Sms.DATE_SENT, 0L)
                put(Telephony.Sms.PROTOCOL, messages.firstOrNull()?.protocolIdentifier)
                put(Telephony.Sms.READ, 0)
                put(Telephony.Sms.SEEN, 0)
                put(Telephony.Sms.STATUS, -1)
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
                put(Telephony.Sms.REPLY_PATH_PRESENT, messages.firstOrNull()?.isReplyPathPresent ?: false)
                put(Telephony.Sms.SERVICE_CENTER, messages.firstOrNull()?.serviceCenterAddress)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.THREAD_ID, threadId)
            }
            context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)
            notifyUser(context, "New text message", "A new text message arrived while Lyd handled SMS maintenance.")
        } catch (error: Exception) {
            Log.e("LydSms", "Could not store incoming SMS", error)
        }
    }
}

/**
 * Retains the raw WAP Push payload while Lyd temporarily holds the SMS role.
 * Full MMS decoding and insertion into the system MMS provider is not yet implemented.
 */
class MmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        val payload = intent.getByteArrayExtra("data") ?: return
        runCatching {
            val directory = java.io.File(context.filesDir, "pending-mms").apply { mkdirs() }
            val destination = java.io.File(directory, "mms-${System.currentTimeMillis()}.pdu")
            destination.writeBytes(payload)
        }.onFailure { Log.e("LydSms", "Could not retain incoming MMS payload", it) }
        notifyUser(context, "MMS received", "The MMS payload was retained privately. It has not been imported into the system messaging database.")
    }
}

private fun notifyUser(context: Context, title: String, message: String) {
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val channelId = "sms-maintenance"
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        manager.createNotificationChannel(
            NotificationChannel(channelId, "SMS maintenance messages", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }
    val notification = android.app.Notification.Builder(context, channelId)
        .setSmallIcon(android.R.drawable.sym_action_chat)
        .setContentTitle(title)
        .setContentText(message)
        .setVisibility(android.app.Notification.VISIBILITY_PRIVATE)
        .setAutoCancel(true)
        .build()
    runCatching { manager.notify(System.currentTimeMillis().toInt(), notification) }
        .onFailure { Log.w("LydSms", "Could not show SMS notification", it) }
}

class SmsRespondService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val destination = intent?.data?.schemeSpecificPart?.takeIf { it.isNotBlank() }
        val body = intent?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        if (!destination.isNullOrBlank() && !body.isNullOrBlank()) {
            runCatching {
                @Suppress("DEPRECATION")
                SmsManager.getDefault().sendTextMessage(destination, null, body, null, null)
            }.onFailure { Log.e("LydSms", "Respond-via-message send failed", it) }
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
