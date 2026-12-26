package com.smsforwarder;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Shared message filtering, cross-source deduplication, and forwarding dispatcher.
 * Used by both {@link NotificationForwarderService} and {@link SmsReceiver} so
 * incoming SMS messages are not double-forwarded when both interceptors fire.
 */
public final class MessageForwardingManager {

    private static final String TAG = "MessageForwarder";
    private static final long DEDUP_WINDOW_MS = 15_000L;
    private static final String FAILURE_CHANNEL_ID = "sms_forwarder_failures";
    private static final int FAILURE_NOTIF_BASE_ID = 3000;

    private static final Map<String, Long> RECENT_BODIES = new ConcurrentHashMap<>();
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();

    private MessageForwardingManager() {
    }

    /**
     * Evaluates deduplication, keyword filters, and sender filters, then dispatches
     * matching messages asynchronously to all configured destinations.
     *
     * @param context          application or service context
     * @param sender           raw sender name or phone number
     * @param senderWithSource display label including source channel/app
     * @param body             message text
     * @return true if the message was accepted for forwarding, false if filtered or deduplicated
     */
    public static boolean processAndForward(Context context, String sender,
                                            String senderWithSource, String body) {
        if (body == null || body.trim().isEmpty()) {
            return false;
        }

        Context appContext = context.getApplicationContext();
        ConfigManager config = new ConfigManager(appContext);
        if (!config.isEnabled()) {
            return false;
        }

        String normalizedBody = body.trim();
        long now = System.currentTimeMillis();
        Long lastSeen = RECENT_BODIES.get(normalizedBody);
        if (lastSeen != null && (now - lastSeen) < DEDUP_WINDOW_MS) {
            Log.d(TAG, "Ignoring duplicate message within window from " + senderWithSource);
            return false;
        }
        RECENT_BODIES.put(normalizedBody, now);
        RECENT_BODIES.entrySet().removeIf(entry -> (now - entry.getValue()) > (DEDUP_WINDOW_MS * 2));

        if (!matchesKeywordFilter(config, normalizedBody)) {
            Log.d(TAG, "Message from " + senderWithSource + " does not match keyword filter");
            return false;
        }

        String safeSender = sender != null ? sender : "";
        if (!matchesSourceFilter(config, safeSender)) {
            Log.d(TAG, "Message sender " + safeSender + " rejected by source whitelist/blacklist");
            return false;
        }

        if (config.isLoopProtectionEnabled()) {
            if (config.isSmsDestinationEnabled()
                    && SmsSafetyGuard.isTargetNumberSender(
                            safeSender, SmsForwarder.parseTargetNumbers(config.getTargetNumber()))) {
                Log.w(TAG, "Loop Guard blocked message from forwarding target number: " + safeSender);
                new ForwardLog(appContext).addEntry(
                        senderWithSource, normalizedBody, "blocked", "Loop Guard",
                        "Sender matches forwarding target number");
                return false;
            }
            if (SmsSafetyGuard.isAlreadyForwardedMessage(normalizedBody)) {
                Log.w(TAG, "Loop Guard blocked already-forwarded message from " + senderWithSource);
                new ForwardLog(appContext).addEntry(
                        senderWithSource, normalizedBody, "blocked", "Loop Guard",
                        "Already forwarded message marker detected");
                return false;
            }
            if (SmsSafetyGuard.isRecentOutboundEcho(appContext, normalizedBody, now)) {
                Log.w(TAG, "Loop Guard blocked recent outbound echo from " + senderWithSource);
                new ForwardLog(appContext).addEntry(
                        senderWithSource, normalizedBody, "blocked", "Loop Guard",
                        "Matches recently forwarded SMS echo");
                return false;
            }
        }

        Log.i(TAG, "Forwarding message from " + senderWithSource + ": " + normalizedBody);
        EXECUTOR.execute(() -> dispatchForwarding(appContext, config, senderWithSource, normalizedBody));
        return true;
    }

    private static boolean matchesKeywordFilter(ConfigManager config, String body) {
        List<String> keywords = config.getKeywords();
        if (keywords.isEmpty()) {
            return true;
        }
        String lowerBody = body.toLowerCase();
        for (String kw : keywords) {
            if (lowerBody.contains(kw.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesSourceFilter(ConfigManager config, String sender) {
        List<String> blacklist = config.getNegativeSourceNumbers();
        for (String black : blacklist) {
            if (!black.isEmpty() && sender.toLowerCase().contains(black.toLowerCase())) {
                return false;
            }
        }

        List<String> whitelist = config.getSourceNumbers();
        if (whitelist.isEmpty()) {
            return true;
        }
        for (String white : whitelist) {
            if (!white.isEmpty() && sender.toLowerCase().contains(white.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    private static void dispatchForwarding(Context context, ConfigManager config,
                                           String sender, String body) {
        ForwardLog log = new ForwardLog(context);
        boolean anyAttempted = false;

        if (config.isSmsDestinationEnabled()) {
            anyAttempted = true;
            SmsForwarder.ForwardResult result =
                    SmsForwarder.forwardSmsWithResult(context, config, sender, body);
            log.addEntry(sender, body, result.status, result.channel, result.errorDetail);
            if (!result.success && !result.notificationAlreadyPosted) {
                notifyForwardingFailure(context, result.channel, sender, body);
            }
        }

        if (config.isNtfyDestinationEnabled()) {
            anyAttempted = true;
            boolean success = NetworkForwarder.sendNtfySync(
                    config.getNtfyServer(), config.getNtfyTopic(), sender, body);
            log.addEntry(sender, body, success, "Instant Push");
            if (!success) {
                notifyForwardingFailure(context, "Instant Push", sender, body);
            }
        }

        if (config.isTelegramDestinationEnabled()) {
            anyAttempted = true;
            boolean success = NetworkForwarder.sendTelegramSync(
                    config.getTelegramBotToken(), config.getTelegramChatId(), sender, body);
            log.addEntry(sender, body, success, "Telegram");
            if (!success) {
                notifyForwardingFailure(context, "Telegram", sender, body);
            }
        }

        if (config.isWebhookDestinationEnabled()) {
            anyAttempted = true;
            boolean success = NetworkForwarder.sendWebhookSync(
                    config.getWebhookUrl(), sender, body);
            log.addEntry(sender, body, success, "Webhook");
            if (!success) {
                notifyForwardingFailure(context, "Webhook", sender, body);
            }
        }

        if (config.isEmailDestinationEnabled()) {
            anyAttempted = true;
            boolean success = SmtpForwarder.sendEmailSync(
                    config.getSmtpHost(),
                    config.getSmtpPort(),
                    config.getEmailUsername(),
                    config.getEmailPassword(),
                    config.getEmailRecipient(),
                    sender,
                    body
            );
            log.addEntry(sender, body, success, "Email");
            if (!success) {
                notifyForwardingFailure(context, "Email", sender, body);
            }
        }

        if (!anyAttempted) {
            log.addEntry(sender, body, false, "Unconfigured");
            notifyForwardingFailure(context, "No Destination Set", sender, body);
        }
    }

    private static void notifyForwardingFailure(Context context, String channel,
                                                String sender, String body) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null) return;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && manager.getNotificationChannel(FAILURE_CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        FAILURE_CHANNEL_ID,
                        "Forwarding Failures",
                        NotificationManager.IMPORTANCE_HIGH
                );
                ch.setDescription("Alerts when a message could not be forwarded");
                manager.createNotificationChannel(ch);
            }

            Intent intent = new Intent(context, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int notifId = FAILURE_NOTIF_BASE_ID + (int) (System.currentTimeMillis() % 1000);
            PendingIntent pendingIntent = PendingIntent.getActivity(
                    context,
                    notifId,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            String snippet = body.length() > 100 ? body.substring(0, 100) + "…" : body;
            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, FAILURE_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_info)
                    .setContentTitle("⚠️ Failed to forward via " + channel)
                    .setContentText("From " + sender + ": " + snippet)
                    .setStyle(new NotificationCompat.BigTextStyle()
                            .bigText("Could not forward message from " + sender + " via " + channel + ".\n\n" + body))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setContentIntent(pendingIntent);

            manager.notify(notifId, builder.build());
        } catch (SecurityException se) {
            Log.w(TAG, "Cannot post failure notification (POST_NOTIFICATIONS not granted)", se);
        } catch (Exception e) {
            Log.e(TAG, "Error posting failure notification", e);
        }
    }
}
