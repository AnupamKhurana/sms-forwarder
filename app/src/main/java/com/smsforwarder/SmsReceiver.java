package com.smsforwarder;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsMessage;
import android.util.Log;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Telephony SMS receiver that captures incoming SMS messages directly.
 *
 * On Android 15+ (API 35–37), NotificationListenerService is blocked from receiving
 * OTP / sensitive notifications unless the app holds a system/companion role.
 * Listening to SMS_RECEIVED directly ensures SMS OTPs and banking alerts are
 * still received and forwarded reliably.
 */
public class SmsReceiver extends BroadcastReceiver {

    private static final String TAG = "SmsReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) {
            return;
        }

        SmsMessage[] messages = Telephony.Sms.Intents.getMessagesFromIntent(intent);
        if (messages == null || messages.length == 0) {
            return;
        }

        // Reassemble multi-part SMS messages grouped by sender
        Map<String, StringBuilder> grouped = new LinkedHashMap<>();
        for (SmsMessage sms : messages) {
            if (sms == null) continue;
            String sender = sms.getDisplayOriginatingAddress();
            if (sender == null || sender.trim().isEmpty()) {
                sender = sms.getOriginatingAddress();
            }
            if (sender == null) sender = "";
            sender = sender.trim();

            String bodyPart = sms.getDisplayMessageBody();
            if (bodyPart == null) {
                bodyPart = sms.getMessageBody();
            }
            if (bodyPart == null) continue;

            grouped.computeIfAbsent(sender, k -> new StringBuilder()).append(bodyPart);
        }

        for (Map.Entry<String, StringBuilder> entry : grouped.entrySet()) {
            String sender = entry.getKey();
            String body = entry.getValue().toString().trim();
            if (body.isEmpty()) continue;

            String senderWithSource = sender.isEmpty() ? "SMS" : sender + " (SMS)";
            Log.d(TAG, "SMS received from " + senderWithSource);
            MessageForwardingManager.processAndForward(context, sender, senderWithSource, body);
        }
    }
}
