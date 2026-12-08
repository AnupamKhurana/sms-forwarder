package com.smsforwarder;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.telephony.SmsManager;
import android.telephony.SubscriptionManager;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Handles SMS forwarding to a target phone number using:
 * 1. Direct background SMS via SmsManager (when SEND_SMS permission is granted)
 * 2. Intent to the system default Messaging App (Google Messages, Samsung Messages, etc.)
 */
public class SmsForwarder {

    private static final String TAG = "SmsForwarder";
    private static final String CHANNEL_SMS_ACTION = "sms_forward_action_channel";
    private static final int NOTIFICATION_BASE_ID = 2000;
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();

    public interface SmsCallback {
        void onResult(boolean success, String message);
    }

    /**
     * Structured result of an SMS forwarding attempt so callers can log the actual
     * delivery channel and failure reason accurately.
     */
    public static final class ForwardResult {
        public final boolean success;
        public final String channel;
        public final String errorDetail;

        public ForwardResult(boolean success, String channel, String errorDetail) {
            this.success = success;
            this.channel = channel;
            this.errorDetail = errorDetail;
        }
    }

    /**
     * Checks if direct background SMS sending is permitted and configured.
     */
    public static boolean isDirectSmsAvailable(Context context, ConfigManager config) {
        if (ConfigManager.METHOD_APP.equals(config.getSmsMethod())) {
            return false;
        }
        return ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Forwards an incoming notification message via SMS according to user settings.
     * Call from a background thread.
     */
    public static boolean forwardSms(Context context, ConfigManager config, String sender, String messageBody) {
        return forwardSmsWithResult(context, config, sender, messageBody).success;
    }

    /**
     * Parses a comma-, semicolon-, or newline-separated list of target phone numbers.
     */
    public static List<String> parseTargetNumbers(String raw) {
        Set<String> unique = new LinkedHashSet<>();
        if (raw != null) {
            for (String part : raw.split("[,;\\n]+")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    unique.add(trimmed);
                }
            }
        }
        return new ArrayList<>(unique);
    }

    /**
     * Forwards an incoming notification message via SMS and returns the actual channel and status.
     * Supports multiple comma-separated target numbers.
     * Call from a background thread.
     */
    public static ForwardResult forwardSmsWithResult(Context context, ConfigManager config, String sender, String messageBody) {
        List<String> targets = parseTargetNumbers(config.getTargetNumber());
        if (targets.isEmpty()) {
            Log.e(TAG, "Target phone number is empty");
            return new ForwardResult(false, "SMS (Direct)", "Target phone number is empty");
        }

        String formattedMessage = "📬 SMS from " + sender + ":\n" + messageBody;
        String method = config.getSmsMethod();
        boolean hasSendPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS)
                == PackageManager.PERMISSION_GRANTED;

        if (ConfigManager.METHOD_APP.equals(method) || (!ConfigManager.METHOD_DIRECT.equals(method) && !hasSendPerm)) {
            String joinedTargets = String.join(", ", targets);
            prepareMessagingAppNotification(context, joinedTargets, formattedMessage, sender, null);
            return new ForwardResult(true, "SMS (Messaging App)", null);
        }

        if (!hasSendPerm) {
            Log.w(TAG, "SEND_SMS permission not granted for direct SMS forwarding");
            prepareMessagingAppNotification(context, String.join(", ", targets), formattedMessage, sender,
                    "SEND_SMS permission missing. Tap to send via Messaging App.");
            return new ForwardResult(false, "SMS (Direct)", "SEND_SMS permission missing");
        }

        int sentCount = 0;
        List<String> failedTargets = new ArrayList<>();
        StringBuilder lastError = new StringBuilder();

        for (String target : targets) {
            StringBuilder errorOut = new StringBuilder();
            if (sendViaSmsManager(context, target, formattedMessage, errorOut)) {
                sentCount++;
            } else {
                failedTargets.add(target);
                if (errorOut.length() > 0) {
                    if (lastError.length() > 0) lastError.append("; ");
                    lastError.append(target).append(": ").append(errorOut);
                }
            }
        }

        if (failedTargets.isEmpty()) {
            return new ForwardResult(true, "SMS (Direct)", null);
        }

        String reason = lastError.length() > 0 ? lastError.toString() : "Unknown SmsManager error";
        String channel = ConfigManager.METHOD_DIRECT.equals(method) ? "SMS (Direct)" : "SMS (Fallback Notification)";
        Log.w(TAG, "Direct SMS failed for " + failedTargets + " (" + reason + ")");
        prepareMessagingAppNotification(context, String.join(", ", failedTargets), formattedMessage, sender,
                "Direct SMS failed (" + reason + "). Tap to send via Messaging App.");
        return new ForwardResult(sentCount > 0, channel, reason);
    }

    /**
     * Resolves the SmsManager bound to the active default SMS subscription on API 31+
     * so multi-SIM devices do not fail with an unbound subscription ID.
     */
    private static SmsManager resolveSmsManager(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SmsManager baseManager = context.getSystemService(SmsManager.class);
            if (baseManager != null) {
                int defaultSmsSubId = SmsManager.getDefaultSmsSubscriptionId();
                if (defaultSmsSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    return baseManager.createForSubscriptionId(defaultSmsSubId);
                }
                return baseManager;
            }
        }
        return SmsManager.getDefault();
    }

    /**
     * Splits an SMS body using SmsManager.divideMessage, falling back to manual
     * chunking on Android 17+ where divideMessage can throw SecurityException: getGroupIdLevel1.
     */
    private static ArrayList<String> divideMessageSafely(SmsManager smsManager, String messageText) {
        try {
            return smsManager.divideMessage(messageText);
        } catch (SecurityException se) {
            Log.w(TAG, "SmsManager.divideMessage threw SecurityException, using manual SMS split", se);
            return splitSmsManually(messageText);
        }
    }

    private static ArrayList<String> splitSmsManually(String text) {
        ArrayList<String> parts = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return parts;
        }
        boolean isAscii = true;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7F) {
                isAscii = false;
                break;
            }
        }
        int singleLimit = isAscii ? 160 : 70;
        int multiLimit = isAscii ? 153 : 67;
        if (text.length() <= singleLimit) {
            parts.add(text);
            return parts;
        }
        for (int i = 0; i < text.length(); i += multiLimit) {
            parts.add(text.substring(i, Math.min(text.length(), i + multiLimit)));
        }
        return parts;
    }

    /**
     * Sends an SMS directly in background using telephony SmsManager.
     */
    public static boolean sendViaSmsManager(Context context, String targetNumber, String messageText) {
        return sendViaSmsManager(context, targetNumber, messageText, null);
    }

    /**
     * Sends an SMS directly in background using telephony SmsManager, capturing any failure reason.
     */
    public static boolean sendViaSmsManager(Context context, String targetNumber, String messageText,
                                            StringBuilder errorOut) {
        try {
            SmsManager smsManager = resolveSmsManager(context);
            if (smsManager == null) {
                String msg = "SmsManager is null on this device";
                Log.e(TAG, msg);
                if (errorOut != null) errorOut.append(msg);
                return false;
            }

            ArrayList<String> parts = divideMessageSafely(smsManager, messageText);
            if (parts == null || parts.isEmpty()) {
                smsManager.sendTextMessage(targetNumber, null, messageText, null, null);
                Log.i(TAG, "Successfully sent SMS to " + targetNumber + " via SmsManager (1 part)");
            } else if (parts.size() > 1) {
                smsManager.sendMultipartTextMessage(targetNumber, null, parts, null, null);
                Log.i(TAG, "Successfully sent SMS to " + targetNumber + " via SmsManager (" + parts.size() + " parts)");
            } else {
                smsManager.sendTextMessage(targetNumber, null, parts.get(0), null, null);
                Log.i(TAG, "Successfully sent SMS to " + targetNumber + " via SmsManager (1 part)");
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to send SMS via SmsManager to " + targetNumber, e);
            if (errorOut != null) {
                String detail = e.getMessage();
                errorOut.append(e.getClass().getSimpleName());
                if (detail != null && !detail.isEmpty()) {
                    errorOut.append(": ").append(detail);
                }
            }
            return false;
        }
    }

    /**
     * Creates an Intent to pre-fill the default messaging app (supports multiple comma-separated numbers).
     */
    public static Intent createMessagingAppIntent(String targetNumber, String messageText) {
        List<String> targets = parseTargetNumbers(targetNumber);
        String smstoUri = targets.isEmpty() ? "" : String.join(";", targets);
        Intent intent = new Intent(Intent.ACTION_SENDTO);
        intent.setData(Uri.parse("smsto:" + smstoUri));
        intent.putExtra("sms_body", messageText);
        intent.putExtra(Intent.EXTRA_TEXT, messageText);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

    /**
     * Posts a notification prompting the user to send the forwarded SMS via the default Messaging App.
     */
    public static void prepareMessagingAppNotification(Context context, String targetNumber,
                                                       String messageText, String originalSender,
                                                       String optionalWarning) {
        createNotificationChannel(context);

        Intent intent = createMessagingAppIntent(targetNumber, messageText);
        int requestCode = (int) (System.currentTimeMillis() % 100000);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        String subText = optionalWarning != null ? optionalWarning : "Tap to send via Messages app";
        String snippet = messageText.length() > 70 ? messageText.substring(0, 70) + "…" : messageText;

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_SMS_ACTION)
                .setSmallIcon(R.drawable.ic_info)
                .setContentTitle("💬 Forward SMS to " + targetNumber)
                .setContentText(snippet)
                .setSubText(subText)
                .setStyle(new NotificationCompat.BigTextStyle()
                        .setBigContentTitle("💬 Forward SMS to " + targetNumber)
                        .bigText((optionalWarning != null ? optionalWarning + "\n\n" : "") + messageText))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .addAction(R.drawable.ic_info, "Open Messages", pendingIntent);

        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null) {
            int notifId = NOTIFICATION_BASE_ID + (int) (System.currentTimeMillis() % 1000);
            manager.notify(notifId, builder.build());
            Log.i(TAG, "Posted Messaging App notification (id=" + notifId + ") for " + targetNumber);
        }
    }

    /**
     * Tests SMS forwarding asynchronously.
     */
    public static void testSms(Context context, ConfigManager config, SmsCallback callback) {
        EXECUTOR.execute(() -> {
            List<String> targets = parseTargetNumbers(config.getTargetNumber());
            if (targets.isEmpty()) {
                deliverResult(callback, false, "Target phone number is empty. Please enter a number.");
                return;
            }

            String joined = String.join(", ", targets);
            String testMessage = "📬 Test message from SMS Forwarder: Forwarding to " + joined + " is active!";
            boolean directAvailable = isDirectSmsAvailable(context, config);

            if (directAvailable) {
                int sentCount = 0;
                StringBuilder errors = new StringBuilder();
                for (String target : targets) {
                    StringBuilder errorOut = new StringBuilder();
                    if (sendViaSmsManager(context, target, testMessage, errorOut)) {
                        sentCount++;
                    } else if (errorOut.length() > 0) {
                        if (errors.length() > 0) errors.append("; ");
                        errors.append(target).append(": ").append(errorOut);
                    }
                }
                if (sentCount == targets.size()) {
                    deliverResult(callback, true, "Test SMS sent directly to " + joined + "!");
                } else {
                    String reason = errors.length() > 0 ? errors.toString() : "Check SIM card or permission.";
                    deliverResult(callback, false, "Sent " + sentCount + "/" + targets.size() + " test SMS. Failed: " + reason);
                }
            } else {
                prepareMessagingAppNotification(context, joined, testMessage, "SMS Forwarder Test", null);
                deliverResult(callback, true, "Messaging App notification generated! Tap notification to send.");
            }
        });
    }

    private static void createNotificationChannel(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null && manager.getNotificationChannel(CHANNEL_SMS_ACTION) == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_SMS_ACTION,
                        "SMS Forwarding Actions",
                        NotificationManager.IMPORTANCE_HIGH
                );
                channel.setDescription("Prompts to open Messaging app for forwarded SMS");
                manager.createNotificationChannel(channel);
            }
        }
    }

    private static void deliverResult(SmsCallback callback, boolean success, String msg) {
        if (callback != null) {
            new Handler(Looper.getMainLooper()).post(() -> callback.onResult(success, msg));
        }
    }
}
