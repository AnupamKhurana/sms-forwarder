package com.smsforwarder;

import android.content.Context;
import android.content.SharedPreferences;
import android.telephony.SmsManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Pure safety helpers and persistent state for preventing:
 * 1. SMS forwarding loops (same-number, two-phone ping-pong, multi-phone rings, echo loops)
 * 2. Silent Android SMS queue bursts & runaway SMS charges (circuit breaker, in-flight tracking, rate/daily limits, GSM-7 segment estimation)
 */
public final class SmsSafetyGuard {

    /** Pure GSM-7 single-septet ASCII prefix (no emoji or brackets that waste septets / trigger UCS-2). */
    public static final String FORMAT_PREFIX = "FWD From ";
    public static final long IN_FLIGHT_TIMEOUT_MS = 20_000L;
    public static final long ECHO_WINDOW_MS = 10 * 60_000L;

    private static final long ONE_MINUTE_MS = 60_000L;
    private static final int MAX_TIMED_OUT_IDS = 20;
    private static final int MAX_ECHO_ENTRIES = 20;
    private static final int ACTIVITY_RESULT_OK = -1; // Activity.RESULT_OK, kept literal for pure JVM unit tests

    private static final String PREFS_NAME = "sms_safety_state";
    private static final String KEY_PAUSED = "sms_paused";
    private static final String KEY_PAUSED_REASON = "sms_paused_reason";
    private static final String KEY_PAUSED_AT = "sms_paused_at";
    private static final String KEY_IN_FLIGHT_ID = "in_flight_id";
    private static final String KEY_IN_FLIGHT_STARTED_AT = "in_flight_started_at";
    private static final String KEY_IN_FLIGHT_TARGET = "in_flight_target";
    private static final String KEY_IN_FLIGHT_PARTS = "in_flight_parts";
    private static final String KEY_IN_FLIGHT_SENDER = "in_flight_sender";
    private static final String KEY_IN_FLIGHT_SNIPPET = "in_flight_snippet";
    private static final String KEY_TIMED_OUT_IDS = "timed_out_ids";
    private static final String KEY_CONSECUTIVE_FAILURES = "consecutive_failures";
    private static final String KEY_MINUTE_TIMESTAMPS = "minute_timestamps";
    private static final String KEY_DAILY_DATE = "daily_date";
    private static final String KEY_DAILY_SEGMENTS = "daily_segments";
    private static final String KEY_OUTBOUND_ECHOES = "outbound_echoes";

    private static final String GSM7_EXTENDED = "^{}\\[~]|€";
    private static final String GSM7_EXTRA_BASIC = "@£$¥èéùìòÇØøÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ¤¡ÄÖÑÜ§¿äöñüà";

    private static final Object STATE_LOCK = new Object();

    private SmsSafetyGuard() {
    }

    // ==================== PURE LOOP & COST HELPERS (JVM-TESTABLE) ====================

    /**
     * Strips everything except ASCII digits '0'-'9'.
     */
    public static String normalizePhoneDigits(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Compares two sender/target identifiers, handling country-code formatting differences
     * (e.g. "+91 98765-43210" vs "09876543210" vs "9876543210") without matching unrelated short codes.
     */
    public static boolean numbersMatch(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        String normA = collapseWhitespace(a);
        String normB = collapseWhitespace(b);
        if (normA.isEmpty() || normB.isEmpty()) {
            return false;
        }
        if (normA.equalsIgnoreCase(normB)) {
            return true;
        }
        if (isPhoneLike(normA) && isPhoneLike(normB)) {
            String da = normalizePhoneDigits(normA);
            String db = normalizePhoneDigits(normB);
            if (da.isEmpty() || db.isEmpty()) {
                return false;
            }
            if (da.equals(db)) {
                return true;
            }
            if (da.length() >= 10 && db.length() >= 10) {
                return da.substring(da.length() - 10).equals(db.substring(db.length() - 10));
            }
        }
        return false;
    }

    private static boolean isPhoneLike(String s) {
        boolean hasDigit = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                return false;
            }
            if (c >= '0' && c <= '9') {
                hasDigit = true;
            }
        }
        return hasDigit;
    }

    private static String collapseWhitespace(String s) {
        return s.trim().replaceAll("\\s+", " ");
    }

    /**
     * Returns true if the incoming sender matches any configured forwarding target number.
     */
    public static boolean isTargetNumberSender(String sender, List<String> targets) {
        if (sender == null || sender.trim().isEmpty() || targets == null || targets.isEmpty()) {
            return false;
        }
        for (String target : targets) {
            if (target != null && !target.trim().isEmpty() && numbersMatch(sender, target)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns any source whitelist entries that overlap with configured target numbers.
     */
    public static List<String> findTargetSourceOverlaps(List<String> targets, List<String> sources) {
        List<String> overlaps = new ArrayList<>();
        if (targets == null || targets.isEmpty() || sources == null || sources.isEmpty()) {
            return overlaps;
        }
        for (String source : sources) {
            if (isTargetNumberSender(source, targets)) {
                overlaps.add(source);
            }
        }
        return overlaps;
    }

    /**
     * Detects messages already forwarded by this app (new GSM-7 format, bracketed format,
     * legacy v1.0/v1.1 emoji format, and test messages) to break multi-phone rings and
     * contact-name-aliased loops.
     */
    public static boolean isAlreadyForwardedMessage(String body) {
        if (body == null || body.trim().isEmpty()) {
            return false;
        }
        String lower = body.toLowerCase(Locale.US);
        return lower.contains("fwd from ")
                || lower.contains("[fwd] from ")
                || lower.contains("📬 sms from ")
                || lower.contains("test message from sms forwarder:");
    }

    /**
     * Returns true if every character in {@code text} can be encoded in GSM-7 (basic or extended).
     */
    public static boolean isGsm7Text(String text) {
        if (text == null || text.isEmpty()) {
            return true;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (GSM7_EXTENDED.indexOf(c) < 0 && !isGsm7Basic(c)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Estimates the number of carrier SMS segments required for {@code text}, accurately
     * distinguishing GSM-7 (basic 1-septet + extended 2-septet) from UCS-2 (UTF-16 code units).
     */
    public static int estimateSmsSegments(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        boolean gsm7 = true;
        int septets = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (GSM7_EXTENDED.indexOf(c) >= 0) {
                septets += 2;
            } else if (isGsm7Basic(c)) {
                septets += 1;
            } else {
                gsm7 = false;
                break;
            }
        }
        if (gsm7) {
            if (septets <= 160) {
                return 1;
            }
            return (septets + 153 - 1) / 153;
        } else {
            int len = text.length();
            if (len <= 70) {
                return 1;
            }
            return (len + 67 - 1) / 67;
        }
    }

    private static boolean isGsm7Basic(char c) {
        if (c == '\n' || c == '\r') {
            return true;
        }
        if (c >= 0x20 && c <= 0x7E) {
            // Backtick (0x60) is NOT in GSM-7; extended chars were already handled before this check.
            return c != '`' && GSM7_EXTENDED.indexOf(c) < 0;
        }
        return GSM7_EXTRA_BASIC.indexOf(c) >= 0;
    }

    /**
     * Evaluates per-minute message count and daily segment cap.
     * Returns null if allowed, or a human-readable block reason if exceeded.
     */
    public static String evaluateRateLimit(int perMinuteUsed, int maxPerMinute,
                                           int dailySegmentsUsed, int incomingSegments, int maxPerDay) {
        if (maxPerMinute > 0 && (perMinuteUsed + 1) > maxPerMinute) {
            return "Per-minute SMS limit reached (" + perMinuteUsed + "/" + maxPerMinute + ")";
        }
        if (maxPerDay > 0 && (dailySegmentsUsed + incomingSegments) > maxPerDay) {
            return "Daily SMS segment limit reached (" + dailySegmentsUsed + "/" + maxPerDay
                    + ", needs " + incomingSegments + ")";
        }
        return null;
    }

    /**
     * Returns true when an SMS send result code should trip the direct-SMS circuit breaker.
     */
    public static boolean shouldTripCircuitBreaker(int resultCode) {
        return resultCode != ACTIVITY_RESULT_OK;
    }

    /**
     * Translates an {@link SmsManager} sent-broadcast result code into a readable description.
     */
    public static String describeSmsError(int resultCode) {
        switch (resultCode) {
            case SmsManager.RESULT_ERROR_GENERIC_FAILURE:
                return "Generic carrier/Android SMS failure";
            case SmsManager.RESULT_ERROR_RADIO_OFF:
                return "Cellular radio is off";
            case SmsManager.RESULT_ERROR_NULL_PDU:
                return "Malformed SMS PDU";
            case SmsManager.RESULT_ERROR_NO_SERVICE:
                return "No cellular service";
            case SmsManager.RESULT_ERROR_LIMIT_EXCEEDED:
                return "Android SMS sending limit exceeded";
            case SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED:
                return "Short code SMS not allowed";
            case SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED:
                return "Short code SMS permanently blocked";
            case SmsManager.RESULT_NETWORK_ERROR:
                return "Cellular network error";
            case SmsManager.RESULT_MODEM_ERROR:
                return "Device modem error";
            case SmsManager.RESULT_SYSTEM_ERROR:
                return "Android telephony system error";
            case SmsManager.RESULT_OPERATION_NOT_ALLOWED:
                return "SMS operation not allowed";
            default:
                return "SMS error code " + resultCode;
        }
    }

    // ==================== PERSISTENT SAFETY STATE ====================

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isSmsPaused(Context context) {
        synchronized (STATE_LOCK) {
            return prefs(context).getBoolean(KEY_PAUSED, false);
        }
    }

    public static String getSmsPausedReason(Context context) {
        synchronized (STATE_LOCK) {
            return prefs(context).getString(KEY_PAUSED_REASON, "");
        }
    }

    public static long getSmsPausedAt(Context context) {
        synchronized (STATE_LOCK) {
            return prefs(context).getLong(KEY_PAUSED_AT, 0L);
        }
    }

    public static void pauseSms(Context context, String reason) {
        synchronized (STATE_LOCK) {
            prefs(context).edit()
                    .putBoolean(KEY_PAUSED, true)
                    .putString(KEY_PAUSED_REASON, reason != null ? reason : "SMS send failure")
                    .putLong(KEY_PAUSED_AT, System.currentTimeMillis())
                    .commit();
        }
    }

    public static void resumeSms(Context context) {
        synchronized (STATE_LOCK) {
            prefs(context).edit()
                    .putBoolean(KEY_PAUSED, false)
                    .remove(KEY_PAUSED_REASON)
                    .remove(KEY_PAUSED_AT)
                    .putInt(KEY_CONSECUTIVE_FAILURES, 0)
                    .remove(KEY_IN_FLIGHT_ID)
                    .remove(KEY_IN_FLIGHT_STARTED_AT)
                    .remove(KEY_IN_FLIGHT_TARGET)
                    .remove(KEY_IN_FLIGHT_PARTS)
                    .remove(KEY_IN_FLIGHT_SENDER)
                    .remove(KEY_IN_FLIGHT_SNIPPET)
                    .commit();
        }
    }

    public static void recordSmsInFlight(Context context, String sendId, String target,
                                         int partsTotal, String sender, String snippet) {
        synchronized (STATE_LOCK) {
            prefs(context).edit()
                    .putString(KEY_IN_FLIGHT_ID, sendId != null ? sendId : "")
                    .putLong(KEY_IN_FLIGHT_STARTED_AT, System.currentTimeMillis())
                    .putString(KEY_IN_FLIGHT_TARGET, target != null ? target : "")
                    .putInt(KEY_IN_FLIGHT_PARTS, partsTotal)
                    .putString(KEY_IN_FLIGHT_SENDER, sender != null ? sender : "")
                    .putString(KEY_IN_FLIGHT_SNIPPET, snippet != null ? snippet : "")
                    .commit();
        }
    }

    public static void clearSmsInFlight(Context context, String sendId) {
        if (sendId == null || sendId.isEmpty()) {
            return;
        }
        synchronized (STATE_LOCK) {
            SharedPreferences sp = prefs(context);
            if (sendId.equals(sp.getString(KEY_IN_FLIGHT_ID, ""))) {
                sp.edit()
                        .remove(KEY_IN_FLIGHT_ID)
                        .remove(KEY_IN_FLIGHT_STARTED_AT)
                        .remove(KEY_IN_FLIGHT_TARGET)
                        .remove(KEY_IN_FLIGHT_PARTS)
                        .remove(KEY_IN_FLIGHT_SENDER)
                        .remove(KEY_IN_FLIGHT_SNIPPET)
                        .commit();
            }
        }
    }

    public static String getInFlightSendId(Context context) {
        synchronized (STATE_LOCK) {
            return prefs(context).getString(KEY_IN_FLIGHT_ID, "");
        }
    }

    public static boolean hasStaleInFlight(Context context, long nowMs, long timeoutMs) {
        synchronized (STATE_LOCK) {
            SharedPreferences sp = prefs(context);
            String id = sp.getString(KEY_IN_FLIGHT_ID, "");
            if (id.isEmpty()) {
                return false;
            }
            long startedAt = sp.getLong(KEY_IN_FLIGHT_STARTED_AT, 0L);
            return startedAt > 0L && (nowMs - startedAt) >= timeoutMs;
        }
    }

    public static void markSendIdTimedOut(Context context, String sendId) {
        if (sendId == null || sendId.isEmpty()) {
            return;
        }
        synchronized (STATE_LOCK) {
            SharedPreferences sp = prefs(context);
            String raw = sp.getString(KEY_TIMED_OUT_IDS, "");
            List<String> ids = new ArrayList<>();
            if (!raw.isEmpty()) {
                for (String part : raw.split(",")) {
                    String trimmed = part.trim();
                    if (!trimmed.isEmpty() && !trimmed.equals(sendId)) {
                        ids.add(trimmed);
                    }
                }
            }
            ids.add(sendId);
            while (ids.size() > MAX_TIMED_OUT_IDS) {
                ids.remove(0);
            }
            sp.edit().putString(KEY_TIMED_OUT_IDS, String.join(",", ids)).commit();
        }
    }

    public static boolean isTimedOutSendId(Context context, String sendId) {
        if (sendId == null || sendId.isEmpty()) {
            return false;
        }
        synchronized (STATE_LOCK) {
            String raw = prefs(context).getString(KEY_TIMED_OUT_IDS, "");
            if (raw.isEmpty()) {
                return false;
            }
            for (String part : raw.split(",")) {
                if (sendId.equals(part.trim())) {
                    return true;
                }
            }
            return false;
        }
    }

    public static int getConsecutiveFailures(Context context) {
        synchronized (STATE_LOCK) {
            return prefs(context).getInt(KEY_CONSECUTIVE_FAILURES, 0);
        }
    }

    public static int incrementConsecutiveFailures(Context context) {
        synchronized (STATE_LOCK) {
            SharedPreferences sp = prefs(context);
            int next = sp.getInt(KEY_CONSECUTIVE_FAILURES, 0) + 1;
            sp.edit().putInt(KEY_CONSECUTIVE_FAILURES, next).commit();
            return next;
        }
    }

    public static void resetConsecutiveFailures(Context context) {
        synchronized (STATE_LOCK) {
            prefs(context).edit().putInt(KEY_CONSECUTIVE_FAILURES, 0).commit();
        }
    }

    public static int getPerMinuteUsed(Context context, long nowMs) {
        synchronized (STATE_LOCK) {
            return parseValidMinuteTimestamps(prefs(context).getString(KEY_MINUTE_TIMESTAMPS, ""), nowMs).size();
        }
    }

    public static int getDailySegmentsUsed(Context context) {
        synchronized (STATE_LOCK) {
            SharedPreferences sp = prefs(context);
            String today = todayDateKey();
            if (!today.equals(sp.getString(KEY_DAILY_DATE, ""))) {
                return 0;
            }
            return sp.getInt(KEY_DAILY_SEGMENTS, 0);
        }
    }

    /**
     * Atomically checks per-minute & daily segment limits and records usage if allowed.
     * Returns null if allowed, or a descriptive block reason if rejected.
     */
    public static String checkAndRecordQuota(Context context, ConfigManager config,
                                             int incomingSegments, long nowMs) {
        int safeSegments = Math.max(1, incomingSegments);
        synchronized (STATE_LOCK) {
            SharedPreferences sp = prefs(context);
            List<Long> validTimestamps = parseValidMinuteTimestamps(
                    sp.getString(KEY_MINUTE_TIMESTAMPS, ""), nowMs);

            String today = todayDateKey();
            int dailyUsed = today.equals(sp.getString(KEY_DAILY_DATE, ""))
                    ? sp.getInt(KEY_DAILY_SEGMENTS, 0) : 0;

            String limitErr = evaluateRateLimit(
                    validTimestamps.size(),
                    config.getSmsMaxPerMinute(),
                    dailyUsed,
                    safeSegments,
                    config.getSmsMaxPerDay()
            );
            if (limitErr != null) {
                return limitErr;
            }

            validTimestamps.add(nowMs);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < validTimestamps.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(validTimestamps.get(i));
            }
            sp.edit()
                    .putString(KEY_MINUTE_TIMESTAMPS, sb.toString())
                    .putString(KEY_DAILY_DATE, today)
                    .putInt(KEY_DAILY_SEGMENTS, dailyUsed + safeSegments)
                    .commit();
            return null;
        }
    }

    public static void resetUsageCounters(Context context) {
        synchronized (STATE_LOCK) {
            prefs(context).edit()
                    .remove(KEY_MINUTE_TIMESTAMPS)
                    .putString(KEY_DAILY_DATE, todayDateKey())
                    .putInt(KEY_DAILY_SEGMENTS, 0)
                    .commit();
        }
    }

    /**
     * Records a SHA-256 hash of a recently sent outbound SMS (never stores raw message text).
     */
    public static void recordOutboundEcho(Context context, String formattedMessage, long nowMs) {
        String hash = hashNormalizedMessage(formattedMessage);
        if (hash == null) {
            return;
        }
        synchronized (STATE_LOCK) {
            SharedPreferences sp = prefs(context);
            List<String> entries = parseValidEchoEntries(sp.getString(KEY_OUTBOUND_ECHOES, ""), nowMs);
            entries.add(nowMs + "|" + hash);
            while (entries.size() > MAX_ECHO_ENTRIES) {
                entries.remove(0);
            }
            sp.edit().putString(KEY_OUTBOUND_ECHOES, String.join(",", entries)).commit();
        }
    }

    /**
     * Returns true if {@code incomingBody} matches the hash of a message we forwarded within {@link #ECHO_WINDOW_MS}.
     */
    public static boolean isRecentOutboundEcho(Context context, String incomingBody, long nowMs) {
        String hash = hashNormalizedMessage(incomingBody);
        if (hash == null) {
            return false;
        }
        synchronized (STATE_LOCK) {
            List<String> entries = parseValidEchoEntries(
                    prefs(context).getString(KEY_OUTBOUND_ECHOES, ""), nowMs);
            for (String entry : entries) {
                int sep = entry.indexOf('|');
                if (sep > 0 && hash.equals(entry.substring(sep + 1))) {
                    return true;
                }
            }
            return false;
        }
    }

    private static List<Long> parseValidMinuteTimestamps(String raw, long nowMs) {
        List<Long> valid = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return valid;
        }
        for (String part : raw.split(",")) {
            try {
                long ts = Long.parseLong(part.trim());
                if (ts <= nowMs && (nowMs - ts) < ONE_MINUTE_MS) {
                    valid.add(ts);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return valid;
    }

    private static List<String> parseValidEchoEntries(String raw, long nowMs) {
        List<String> valid = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return valid;
        }
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            int sep = trimmed.indexOf('|');
            if (sep <= 0) continue;
            try {
                long ts = Long.parseLong(trimmed.substring(0, sep));
                if (ts <= nowMs && (nowMs - ts) <= ECHO_WINDOW_MS) {
                    valid.add(trimmed);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return valid;
    }

    private static String todayDateKey() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    private static String hashNormalizedMessage(String text) {
        if (text == null) {
            return null;
        }
        String normalized = collapseWhitespace(text).toLowerCase(Locale.US);
        if (normalized.isEmpty()) {
            return null;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(normalized.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            return null;
        }
    }
}
