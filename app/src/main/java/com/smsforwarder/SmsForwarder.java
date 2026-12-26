package com.smsforwarder;

import android.Manifest;
import android.app.Activity;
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
import android.provider.Settings;
import android.telephony.ServiceState;
import android.telephony.SmsManager;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Handles SMS forwarding to target phone number(s) using:
 * 1. Direct background SMS via SmsManager with explicit sent-confirmation tracking,
 *    pre-flight cellular readiness checks, circuit-breaker pause on failure/hang,
 *    per-minute/daily segment rate limits, and pure GSM-7 prefixing.
 * 2. Intent to the system default Messaging App (Google Messages, Samsung Messages, etc.).
 */
public class SmsForwarder {

    private static final String TAG = "SmsForwarder";
    private static final String CHANNEL_SMS_ACTION = "sms_forward_action_channel";
    private static final int NOTIFICATION_BASE_ID = 2000;
    private static final int NOTIFICATION_PAUSED_ID = 2999;

    public static final String ACTION_SMS_SENT = "com.smsforwarder.SMS_SENT";
    public static final String EXTRA_SEND_ID = "send_id";
    public static final String EXTRA_PART_INDEX = "part_index";
    public static final String EXTRA_PARTS_TOTAL = "parts_total";
    public static final String EXTRA_TARGET = "target";
    public static final String EXTRA_SENDER = "sender";
    public static final String EXTRA_SNIPPET = "snippet";

    private static final Object SEND_LOCK = new Object();
    private static final AtomicInteger REQ_CODE_SEQ =
            new AtomicInteger((int) (System.currentTimeMillis() & 0x3FFFFFFF));
    private static final Map<String, PendingSend> PENDING_SENDS = new ConcurrentHashMap<>();
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();

    public interface SmsCallback {
        void onResult(boolean success, String message);
    }

    /**
     * Structured result of an SMS forwarding attempt so callers can log the actual
     * delivery channel, status ("sent", "failed", "blocked"), and failure reason accurately.
     */
    public static final class ForwardResult {
        public final boolean success;
        public final String channel;
        public final String errorDetail;
        public final String status;
        public final boolean notificationAlreadyPosted;

        public ForwardResult(boolean success, String channel, String errorDetail) {
            this(success, channel, errorDetail, success ? "sent" : "failed", false);
        }

        public ForwardResult(boolean success, String channel, String errorDetail,
                             String status, boolean notificationAlreadyPosted) {
            this.success = success;
            this.channel = channel;
            this.errorDetail = errorDetail;
            this.status = status != null ? status : (success ? "sent" : "failed");
            this.notificationAlreadyPosted = notificationAlreadyPosted;
        }
    }

    private static final class PendingSend {
        final boolean[] received;
        final CountDownLatch latch;
        final AtomicInteger firstErrorCode = new AtomicInteger(Activity.RESULT_OK);

        PendingSend(int partsTotal) {
            int count = Math.max(1, partsTotal);
            this.received = new boolean[count];
            this.latch = new CountDownLatch(count);
        }

        synchronized void recordPart(int partIndex, int resultCode) {
            if (resultCode != Activity.RESULT_OK) {
                firstErrorCode.compareAndSet(Activity.RESULT_OK, resultCode);
            }
            if (partIndex >= 0 && partIndex < received.length) {
                if (!received[partIndex]) {
                    received[partIndex] = true;
                    latch.countDown();
                }
            } else {
                latch.countDown();
            }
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
     * Pre-flight cellular readiness check to avoid handing SMSes to Android's internal
     * SmsManager queue when airplane mode, SIM state, or radio service clearly cannot send.
     * Returns null if ready, or a human-readable reason to skip.
     */
    public static String checkSmsReadiness(Context context) {
        try {
            if (Settings.Global.getInt(context.getContentResolver(),
                    Settings.Global.AIRPLANE_MODE_ON, 0) != 0) {
                return "Airplane mode is on";
            }
        } catch (Exception ignored) {
        }

        try {
            TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null) {
                int simState = tm.getSimState();
                switch (simState) {
                    case TelephonyManager.SIM_STATE_ABSENT:
                        return "No SIM card inserted";
                    case TelephonyManager.SIM_STATE_PIN_REQUIRED:
                        return "SIM card is PIN-locked";
                    case TelephonyManager.SIM_STATE_PUK_REQUIRED:
                        return "SIM card is PUK-locked";
                    case TelephonyManager.SIM_STATE_NETWORK_LOCKED:
                        return "SIM card is network-locked";
                    case TelephonyManager.SIM_STATE_NOT_READY:
                        return "SIM card is not ready";
                    case TelephonyManager.SIM_STATE_PERM_DISABLED:
                        return "SIM card is permanently disabled";
                    case TelephonyManager.SIM_STATE_CARD_IO_ERROR:
                        return "SIM card I/O error";
                    case TelephonyManager.SIM_STATE_CARD_RESTRICTED:
                        return "SIM card is carrier-restricted";
                    default:
                        break;
                }

                String netOp = tm.getNetworkOperator();
                String netOpName = tm.getNetworkOperatorName();
                if ((netOp == null || netOp.trim().isEmpty())
                        && (netOpName == null || netOpName.trim().isEmpty())) {
                    return "No cellular network registered";
                }

                try {
                    ServiceState serviceState = tm.getServiceState();
                    if (serviceState != null) {
                        int state = serviceState.getState();
                        if (state == ServiceState.STATE_OUT_OF_SERVICE) {
                            return "Cellular network is out of service";
                        } else if (state == ServiceState.STATE_POWER_OFF) {
                            return "Cellular radio is powered off";
                        } else if (state == ServiceState.STATE_EMERGENCY_ONLY) {
                            return "Cellular network is emergency-calls only";
                        }
                    }
                } catch (Throwable ignored) {
                    // READ_PHONE_STATE is intentionally not requested; fall back to SIM & airplane checks.
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Unable to inspect TelephonyManager state", e);
        }

        return null;
    }

    /**
     * Called by {@link SmsSentReceiver} when Android reports the send result for an SMS part.
     */
    public static void onPartSendResult(Context context, String sendId, int partIndex, int partsTotal,
                                        int resultCode, String target, String sender, String snippet) {
        if (sendId == null || sendId.isEmpty()) {
            return;
        }

        PendingSend pending = PENDING_SENDS.get(sendId);
        if (pending != null) {
            pending.recordPart(partIndex, resultCode);
            return;
        }

        // Late callback after timeout or process restart: never resend or re-queue.
        boolean knownLate = SmsSafetyGuard.isTimedOutSendId(context, sendId)
                || sendId.equals(SmsSafetyGuard.getInFlightSendId(context));
        if (!knownLate) {
            return;
        }

        SmsSafetyGuard.clearSmsInFlight(context, sendId);
        String logSender = (sender != null && !sender.isEmpty()) ? sender : (target != null ? target : "SMS");
        String logBody = snippet != null ? snippet : "";
        ForwardLog log = new ForwardLog(context);

        String partNote = partsTotal > 1 ? " (part " + (partIndex + 1) + "/" + partsTotal + ")" : "";
        if (resultCode == Activity.RESULT_OK) {
            Log.w(TAG, "Late SMS sent confirmation received for " + sendId + " (target=" + target + ")" + partNote);
            log.addEntry(logSender, logBody, "sent", "SMS (Direct - Late)",
                    "Delivered later by Android after previous timeout" + partNote);
        } else {
            String errDesc = SmsSafetyGuard.describeSmsError(resultCode) + partNote;
            Log.w(TAG, "Late SMS send failure for " + sendId + ": " + errDesc);
            SmsSafetyGuard.incrementConsecutiveFailures(context);
            ConfigManager config = new ConfigManager(context);
            if (config.isSmsPauseOnFailure() && SmsSafetyGuard.shouldTripCircuitBreaker(resultCode)) {
                SmsSafetyGuard.pauseSms(context, errDesc);
                postPausedNotification(context, errDesc);
            }
            log.addEntry(logSender, logBody, "failed", "SMS (Direct - Late)", errDesc);
        }
    }

    /**
     * Forwards an incoming notification message via SMS and returns the actual channel and status.
     * Supports multiple comma-separated target numbers.
     * Call from a background thread.
     */
    public static ForwardResult forwardSmsWithResult(Context context, ConfigManager config,
                                                     String sender, String messageBody) {
        List<String> targets = parseTargetNumbers(config.getTargetNumber());
        if (targets.isEmpty()) {
            Log.e(TAG, "Target phone number is empty");
            return new ForwardResult(false, "SMS (Direct)", "Target phone number is empty");
        }

        String formattedMessage = SmsSafetyGuard.FORMAT_PREFIX + sender + ":\n" + messageBody;
        String method = config.getSmsMethod();
        boolean hasSendPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS)
                == PackageManager.PERMISSION_GRANTED;

        if (ConfigManager.METHOD_APP.equals(method) || (!ConfigManager.METHOD_DIRECT.equals(method) && !hasSendPerm)) {
            String joinedTargets = String.join(", ", targets);
            prepareMessagingAppNotification(context, joinedTargets, formattedMessage, sender, null);
            return new ForwardResult(true, "SMS (Messaging App)", null, "sent", true);
        }

        if (!hasSendPerm) {
            Log.w(TAG, "SEND_SMS permission not granted for direct SMS forwarding");
            prepareMessagingAppNotification(context, String.join(", ", targets), formattedMessage, sender,
                    "SEND_SMS permission missing. Tap to send via Messaging App.");
            return new ForwardResult(false, "SMS (Direct)", "SEND_SMS permission missing", "failed", true);
        }

        synchronized (SEND_LOCK) {
            Context appContext = context.getApplicationContext();
            boolean pauseOnFailure = config.isSmsPauseOnFailure();

            // 1. Circuit breaker: if already paused, refuse to queue more SMSes
            if (pauseOnFailure && SmsSafetyGuard.isSmsPaused(appContext)) {
                String pausedReason = SmsSafetyGuard.getSmsPausedReason(appContext);
                Log.w(TAG, "Direct SMS is paused (" + pausedReason + "); skipping send");
                return new ForwardResult(false, "SMS (Paused)", pausedReason, "blocked", true);
            }

            // 2. Stale in-flight check (e.g. app was killed while previous SMS was unconfirmed)
            long now = System.currentTimeMillis();
            if (SmsSafetyGuard.hasStaleInFlight(appContext, now, SmsSafetyGuard.IN_FLIGHT_TIMEOUT_MS)) {
                String staleId = SmsSafetyGuard.getInFlightSendId(appContext);
                SmsSafetyGuard.markSendIdTimedOut(appContext, staleId);
                SmsSafetyGuard.clearSmsInFlight(appContext, staleId);
                String reason = "Previous SMS was never confirmed by Android (possible silent queue)";
                if (pauseOnFailure) {
                    SmsSafetyGuard.pauseSms(appContext, reason);
                    postPausedNotification(appContext, reason);
                    return new ForwardResult(false, "SMS (Paused)", reason, "failed", true);
                } else {
                    new ForwardLog(appContext).addEntry(sender, messageBody, "failed",
                            "SMS (Stale In-Flight)", reason);
                }
            }

            // 3. Pre-flight readiness check (do not permanently pause — auto-recovers when service returns)
            String readinessErr = checkSmsReadiness(appContext);
            if (readinessErr != null) {
                Log.w(TAG, "Skipping direct SMS due to readiness check: " + readinessErr);
                prepareMessagingAppNotification(appContext, String.join(", ", targets),
                        formattedMessage, sender,
                        "Skipped direct SMS (" + readinessErr + ") to avoid Android queuing. Tap to send manually.");
                return new ForwardResult(false, "SMS (Skipped - No Service)", readinessErr, "failed", true);
            }

            // 4. Send sequentially with quota check and stop-on-first-failure
            int sentCount = 0;
            int segments = SmsSafetyGuard.estimateSmsSegments(formattedMessage);

            for (int i = 0; i < targets.size(); i++) {
                String target = targets.get(i);

                String quotaErr = SmsSafetyGuard.checkAndRecordQuota(
                        appContext, config, segments, System.currentTimeMillis());
                if (quotaErr != null) {
                    List<String> skipped = targets.subList(i, targets.size());
                    Log.w(TAG, "SMS quota blocked target(s) " + skipped + ": " + quotaErr);
                    if (sentCount > 0) {
                        String detail = "Sent " + sentCount + "/" + targets.size()
                                + "; skipped " + String.join(", ", skipped) + " (" + quotaErr + ")";
                        return new ForwardResult(true, "SMS (Partial - Limit)", detail, "sent", true);
                    }
                    return new ForwardResult(false, "SMS (Limit)", quotaErr, "blocked", true);
                }

                StringBuilder errorOut = new StringBuilder();
                boolean sent = sendViaSmsManagerWithConfirmation(
                        appContext, target, formattedMessage, sender, messageBody, pauseOnFailure, errorOut);
                if (sent) {
                    sentCount++;
                } else {
                    String errMsg = errorOut.length() > 0 ? errorOut.toString() : "Unknown SmsManager error";
                    List<String> remaining = targets.subList(i + 1, targets.size());
                    String detail = target + ": " + errMsg;
                    if (!remaining.isEmpty()) {
                        detail += "; skipped " + String.join(", ", remaining);
                    }
                    String channel = pauseOnFailure
                            ? "SMS (Paused)"
                            : (ConfigManager.METHOD_DIRECT.equals(method) ? "SMS (Direct)" : "SMS (Fallback Notification)");
                    if (!pauseOnFailure) {
                        List<String> failedAndRemaining = targets.subList(i, targets.size());
                        prepareMessagingAppNotification(appContext, String.join(", ", failedAndRemaining),
                                formattedMessage, sender,
                                "Direct SMS failed (" + errMsg + "). Tap to send via Messaging App.");
                    }
                    return new ForwardResult(sentCount > 0, channel, detail,
                            sentCount > 0 ? "sent" : "failed", true);
                }
            }

            return new ForwardResult(true, "SMS (Direct)", null, "sent", false);
        }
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
        boolean isGsm7 = SmsSafetyGuard.isGsm7Text(text);
        int singleLimit = isGsm7 ? 160 : 70;
        int multiLimit = isGsm7 ? 153 : 67;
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
     * Sends an SMS directly in background using telephony SmsManager with confirmation.
     */
    public static boolean sendViaSmsManager(Context context, String targetNumber, String messageText) {
        return sendViaSmsManager(context, targetNumber, messageText, null);
    }

    /**
     * Sends an SMS directly in background using telephony SmsManager with confirmation,
     * capturing any failure reason.
     */
    public static boolean sendViaSmsManager(Context context, String targetNumber, String messageText,
                                            StringBuilder errorOut) {
        Context appContext = context.getApplicationContext();
        boolean pauseOnFailure = new ConfigManager(appContext).isSmsPauseOnFailure();
        return sendViaSmsManagerWithConfirmation(
                appContext, targetNumber, messageText, targetNumber, messageText, pauseOnFailure, errorOut);
    }

    private static boolean sendViaSmsManagerWithConfirmation(Context context, String targetNumber,
                                                             String messageText, String originalSender,
                                                             String snippet, boolean tripBreakerOnFailure,
                                                             StringBuilder errorOut) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            String msg = "Refused to block main thread waiting for SMS confirmation";
            Log.e(TAG, msg);
            if (errorOut != null) errorOut.append(msg);
            return false;
        }

        SmsManager smsManager = resolveSmsManager(context);
        if (smsManager == null) {
            String msg = "SmsManager is null on this device";
            Log.e(TAG, msg);
            if (errorOut != null) errorOut.append(msg);
            return false;
        }

        ArrayList<String> parts = divideMessageSafely(smsManager, messageText);
        int partsTotal = (parts == null || parts.isEmpty()) ? 1 : parts.size();
        String sendId = UUID.randomUUID().toString();
        PendingSend pending = new PendingSend(partsTotal);

        PENDING_SENDS.put(sendId, pending);
        SmsSafetyGuard.recordSmsInFlight(context, sendId, targetNumber, partsTotal, originalSender, snippet);

        try {
            if (partsTotal > 1) {
                ArrayList<PendingIntent> sentIntents = new ArrayList<>(partsTotal);
                for (int i = 0; i < partsTotal; i++) {
                    sentIntents.add(createSentPendingIntent(
                            context, sendId, i, partsTotal, targetNumber, originalSender, snippet));
                }
                smsManager.sendMultipartTextMessage(targetNumber, null, parts, sentIntents, null);
            } else {
                String singleText = (parts != null && !parts.isEmpty()) ? parts.get(0) : messageText;
                PendingIntent sentIntent = createSentPendingIntent(
                        context, sendId, 0, 1, targetNumber, originalSender, snippet);
                smsManager.sendTextMessage(targetNumber, null, singleText, sentIntent, null);
            }
        } catch (Exception e) {
            PENDING_SENDS.remove(sendId);
            SmsSafetyGuard.clearSmsInFlight(context, sendId);
            SmsSafetyGuard.incrementConsecutiveFailures(context);

            String detail = e.getClass().getSimpleName()
                    + (e.getMessage() != null && !e.getMessage().isEmpty() ? ": " + e.getMessage() : "");
            Log.e(TAG, "Failed to invoke SmsManager for " + targetNumber + ": " + detail, e);
            if (tripBreakerOnFailure) {
                SmsSafetyGuard.pauseSms(context, detail);
                postPausedNotification(context, detail);
            }
            if (errorOut != null) errorOut.append(detail);
            return false;
        }

        boolean confirmed;
        try {
            confirmed = pending.latch.await(SmsSafetyGuard.IN_FLIGHT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            confirmed = false;
        } finally {
            PENDING_SENDS.remove(sendId);
        }

        if (!confirmed) {
            SmsSafetyGuard.markSendIdTimedOut(context, sendId);
            SmsSafetyGuard.clearSmsInFlight(context, sendId);
            SmsSafetyGuard.incrementConsecutiveFailures(context);
            String reason = tripBreakerOnFailure
                    ? "Unconfirmed after 20s - paused to prevent Android SMS queue burst"
                    : "SMS send unconfirmed after 20s";
            Log.w(TAG, "SMS to " + targetNumber + " timed out (" + sendId + ")");
            if (tripBreakerOnFailure) {
                SmsSafetyGuard.pauseSms(context, reason);
                postPausedNotification(context, reason);
            }
            if (errorOut != null) errorOut.append(reason);
            return false;
        }

        int errorCode = pending.firstErrorCode.get();
        if (errorCode != Activity.RESULT_OK) {
            SmsSafetyGuard.clearSmsInFlight(context, sendId);
            SmsSafetyGuard.incrementConsecutiveFailures(context);
            String reason = SmsSafetyGuard.describeSmsError(errorCode);
            Log.w(TAG, "SMS to " + targetNumber + " failed with " + reason + " (code=" + errorCode + ")");
            if (tripBreakerOnFailure && SmsSafetyGuard.shouldTripCircuitBreaker(errorCode)) {
                SmsSafetyGuard.pauseSms(context, reason);
                postPausedNotification(context, reason);
            }
            if (errorOut != null) errorOut.append(reason);
            return false;
        }

        SmsSafetyGuard.clearSmsInFlight(context, sendId);
        SmsSafetyGuard.resetConsecutiveFailures(context);
        SmsSafetyGuard.recordOutboundEcho(context, messageText, System.currentTimeMillis());
        Log.i(TAG, "Confirmed SMS sent to " + targetNumber + " (" + partsTotal + " part(s))");
        return true;
    }

    private static PendingIntent createSentPendingIntent(Context context, String sendId, int partIndex,
                                                         int partsTotal, String target,
                                                         String sender, String snippet) {
        Intent intent = new Intent(context, SmsSentReceiver.class);
        intent.setAction(ACTION_SMS_SENT);
        intent.putExtra(EXTRA_SEND_ID, sendId);
        intent.putExtra(EXTRA_PART_INDEX, partIndex);
        intent.putExtra(EXTRA_PARTS_TOTAL, partsTotal);
        intent.putExtra(EXTRA_TARGET, target);
        intent.putExtra(EXTRA_SENDER, sender);
        intent.putExtra(EXTRA_SNIPPET, snippet);

        int reqCode = REQ_CODE_SEQ.incrementAndGet() & 0x7FFFFFFF;
        return PendingIntent.getBroadcast(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    /**
     * Posts or updates a single notification informing the user that direct SMS forwarding
     * has been paused to prevent Android SMS queue bursts and unexpected carrier charges.
     */
    public static void postPausedNotification(Context context, String reason) {
        try {
            createNotificationChannel(context);

            Intent intent = new Intent(context, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pendingIntent = PendingIntent.getActivity(
                    context,
                    NOTIFICATION_PAUSED_ID,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            String detail = (reason != null && !reason.trim().isEmpty())
                    ? reason : "Android failed to confirm SMS delivery";
            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_SMS_ACTION)
                    .setSmallIcon(R.drawable.ic_info)
                    .setContentTitle("Direct SMS Forwarding Paused")
                    .setContentText(detail)
                    .setStyle(new NotificationCompat.BigTextStyle()
                            .setBigContentTitle("Direct SMS Forwarding Paused")
                            .bigText(detail + "\n\nDirect SMS was paused so your Messages app won't build up 'Not sent' SMSes and auto-retry them later. Check your Messages app and delete any 'Not sent' message, then open SMS Forwarder to resume."))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setContentIntent(pendingIntent);

            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.notify(NOTIFICATION_PAUSED_ID, builder.build());
            }
        } catch (SecurityException se) {
            Log.w(TAG, "Cannot post paused notification (POST_NOTIFICATIONS not granted)", se);
        } catch (Exception e) {
            Log.e(TAG, "Error posting paused notification", e);
        }
    }

    /**
     * Dismisses the direct-SMS paused notification when forwarding is resumed.
     */
    public static void cancelPausedNotification(Context context) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.cancel(NOTIFICATION_PAUSED_ID);
            }
        } catch (Exception ignored) {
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
        try {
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
                    .setContentTitle("Forward SMS to " + targetNumber)
                    .setContentText(snippet)
                    .setSubText(subText)
                    .setStyle(new NotificationCompat.BigTextStyle()
                            .setBigContentTitle("Forward SMS to " + targetNumber)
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
        } catch (SecurityException se) {
            Log.w(TAG, "Cannot post Messaging App notification (POST_NOTIFICATIONS not granted)", se);
        } catch (Exception e) {
            Log.e(TAG, "Error posting Messaging App notification", e);
        }
    }

    /**
     * Tests SMS forwarding asynchronously.
     * A confirmed passing direct test clears any paused circuit-breaker state.
     */
    public static void testSms(Context context, ConfigManager config, SmsCallback callback) {
        final Context appContext = context.getApplicationContext();
        EXECUTOR.execute(() -> {
            List<String> targets = parseTargetNumbers(config.getTargetNumber());
            if (targets.isEmpty()) {
                deliverResult(callback, false, "Target phone number is empty. Please enter a number.");
                return;
            }

            String joined = String.join(", ", targets);
            String testMessage = "Test message from SMS Forwarder: Forwarding to " + joined + " is active!";
            boolean directAvailable = isDirectSmsAvailable(appContext, config);

            if (directAvailable) {
                synchronized (SEND_LOCK) {
                    String readinessErr = checkSmsReadiness(appContext);
                    if (readinessErr != null) {
                        deliverResult(callback, false, "Cannot send test SMS: " + readinessErr);
                        return;
                    }

                    int sentCount = 0;
                    StringBuilder errors = new StringBuilder();
                    for (String target : targets) {
                        StringBuilder errorOut = new StringBuilder();
                        if (sendViaSmsManagerWithConfirmation(
                                appContext, target, testMessage, "SMS Forwarder Test", testMessage, false, errorOut)) {
                            sentCount++;
                        } else if (errorOut.length() > 0) {
                            if (errors.length() > 0) errors.append("; ");
                            errors.append(target).append(": ").append(errorOut);
                        }
                    }
                    if (sentCount == targets.size()) {
                        SmsSafetyGuard.resumeSms(appContext);
                        cancelPausedNotification(appContext);
                        deliverResult(callback, true, "Test SMS confirmed sent to " + joined + "!");
                    } else {
                        String reason = errors.length() > 0 ? errors.toString() : "Check SIM card or permission.";
                        deliverResult(callback, false, "Sent " + sentCount + "/" + targets.size() + " test SMS. Failed: " + reason);
                    }
                }
            } else {
                prepareMessagingAppNotification(appContext, joined, testMessage, "SMS Forwarder Test", null);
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
