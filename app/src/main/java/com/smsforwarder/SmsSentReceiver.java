package com.smsforwarder;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Receives Android SmsManager sent-confirmation broadcasts so {@link SmsForwarder}
 * can verify real carrier/telephony acceptance instead of blindly queuing SMSes.
 */
public class SmsSentReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !SmsForwarder.ACTION_SMS_SENT.equals(intent.getAction())) {
            return;
        }
        String sendId = intent.getStringExtra(SmsForwarder.EXTRA_SEND_ID);
        int partIndex = intent.getIntExtra(SmsForwarder.EXTRA_PART_INDEX, 0);
        int partsTotal = intent.getIntExtra(SmsForwarder.EXTRA_PARTS_TOTAL, 1);
        String target = intent.getStringExtra(SmsForwarder.EXTRA_TARGET);
        String sender = intent.getStringExtra(SmsForwarder.EXTRA_SENDER);
        String snippet = intent.getStringExtra(SmsForwarder.EXTRA_SNIPPET);

        SmsForwarder.onPartSendResult(
                context.getApplicationContext(),
                sendId,
                partIndex,
                partsTotal,
                getResultCode(),
                target,
                sender,
                snippet
        );
    }
}
