package com.smsforwarder;

import android.telephony.SmsManager;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SmsSafetyGuardTest {

    @Test
    public void normalizePhoneDigits_stripsFormatting() {
        assertEquals("919876543210", SmsSafetyGuard.normalizePhoneDigits("+91 98765-43210"));
        assertEquals("5551234567", SmsSafetyGuard.normalizePhoneDigits("(555) 123-4567"));
        assertEquals("", SmsSafetyGuard.normalizePhoneDigits(null));
        assertEquals("", SmsSafetyGuard.normalizePhoneDigits("HDFC-BANK"));
    }

    @Test
    public void numbersMatch_handlesCountryCodesAndAvoidsShortCodeCollisions() {
        assertTrue(SmsSafetyGuard.numbersMatch("+91 98765-43210", "9876543210"));
        assertTrue(SmsSafetyGuard.numbersMatch("09876543210", "+919876543210"));
        assertTrue(SmsSafetyGuard.numbersMatch("+1 (555) 123-4567", "5551234567"));
        assertFalse(SmsSafetyGuard.numbersMatch("+919876543210", "+919876543211"));

        // Short codes must not false-match longer numbers
        assertFalse(SmsSafetyGuard.numbersMatch("12345", "9999912345"));
        assertTrue(SmsSafetyGuard.numbersMatch("12345", "12345"));

        // Alphanumeric sender IDs
        assertTrue(SmsSafetyGuard.numbersMatch("HDFC", "hdfc"));
        assertFalse(SmsSafetyGuard.numbersMatch("HDFC", "ICICI"));
        assertFalse(SmsSafetyGuard.numbersMatch("HDFC9876543210", "9876543210"));
    }

    @Test
    public void isTargetNumberSender_andOverlaps() {
        List<String> targets = Arrays.asList("+91 9876543210", "+1 555-222-3333");
        assertTrue(SmsSafetyGuard.isTargetNumberSender("9876543210", targets));
        assertTrue(SmsSafetyGuard.isTargetNumberSender("5552223333", targets));
        assertFalse(SmsSafetyGuard.isTargetNumberSender("+919811111111", targets));
        assertFalse(SmsSafetyGuard.isTargetNumberSender("HDFCBK", targets));

        List<String> sources = Arrays.asList("HDFC", "09876543210", "Amazon");
        List<String> overlaps = SmsSafetyGuard.findTargetSourceOverlaps(targets, sources);
        assertEquals(Collections.singletonList("09876543210"), overlaps);
    }

    @Test
    public void isAlreadyForwardedMessage_detectsAllMarkers() {
        assertTrue(SmsSafetyGuard.isAlreadyForwardedMessage("FWD From Bank:\nOTP 123456"));
        assertTrue(SmsSafetyGuard.isAlreadyForwardedMessage("fwd from +919876543210:\nhello"));
        assertTrue(SmsSafetyGuard.isAlreadyForwardedMessage("[FWD] From Bank:\nOTP 123456"));
        assertTrue(SmsSafetyGuard.isAlreadyForwardedMessage("📬 SMS from Bank:\nOTP 123456"));
        assertTrue(SmsSafetyGuard.isAlreadyForwardedMessage(
                "Test message from SMS Forwarder: Forwarding to +919876543210 is active!"));
        assertTrue(SmsSafetyGuard.isAlreadyForwardedMessage(
                "📬 Test message from SMS Forwarder: Forwarding to +919876543210 is active!"));

        assertFalse(SmsSafetyGuard.isAlreadyForwardedMessage("Your OTP is 482910. Valid for 5 mins."));
        assertFalse(SmsSafetyGuard.isAlreadyForwardedMessage(""));
        assertFalse(SmsSafetyGuard.isAlreadyForwardedMessage(null));
    }

    @Test
    public void estimateSmsSegments_gsm7ExtendedAndUcs2() {
        assertEquals(0, SmsSafetyGuard.estimateSmsSegments(null));
        assertEquals(0, SmsSafetyGuard.estimateSmsSegments(""));

        // Pure GSM-7 ASCII
        String a160 = repeat('a', 160);
        String a161 = repeat('a', 161);
        String a306 = repeat('a', 306);
        String a307 = repeat('a', 307);
        assertEquals(1, SmsSafetyGuard.estimateSmsSegments(a160));
        assertEquals(2, SmsSafetyGuard.estimateSmsSegments(a161));
        assertEquals(2, SmsSafetyGuard.estimateSmsSegments(a306));
        assertEquals(3, SmsSafetyGuard.estimateSmsSegments(a307));

        // Extended GSM-7 characters (e.g. '[', ']', '€') cost 2 septets each
        String ext161Septets = repeat('a', 159) + "[";
        assertEquals(2, SmsSafetyGuard.estimateSmsSegments(ext161Septets));

        // Backtick is not in GSM-7 -> UCS-2 (70/67)
        String backtick71 = repeat('a', 70) + "`";
        assertEquals(2, SmsSafetyGuard.estimateSmsSegments(backtick71));

        // Emoji triggers UCS-2 (2 UTF-16 code units for 📬)
        String emoji70 = "📬" + repeat('a', 68);
        String emoji71 = "📬" + repeat('a', 69);
        assertEquals(1, SmsSafetyGuard.estimateSmsSegments(emoji70));
        assertEquals(2, SmsSafetyGuard.estimateSmsSegments(emoji71));

        // Formatted outbound message with new ASCII prefix stays 1 GSM-7 segment
        String forwarded = SmsSafetyGuard.FORMAT_PREFIX + "+919876543210:\nYour OTP is 123456 for payment.";
        assertEquals(1, SmsSafetyGuard.estimateSmsSegments(forwarded));
    }

    @Test
    public void evaluateRateLimit_enforcesPerMinuteAndDailySegments() {
        assertNull(SmsSafetyGuard.evaluateRateLimit(0, 5, 0, 1, 20));
        assertNull(SmsSafetyGuard.evaluateRateLimit(4, 5, 18, 2, 20));

        String perMinErr = SmsSafetyGuard.evaluateRateLimit(5, 5, 5, 1, 20);
        assertNotNull(perMinErr);
        assertTrue(perMinErr.contains("Per-minute"));

        String dailyErr = SmsSafetyGuard.evaluateRateLimit(1, 5, 19, 2, 20);
        assertNotNull(dailyErr);
        assertTrue(dailyErr.contains("Daily"));

        // 0 means unlimited
        assertNull(SmsSafetyGuard.evaluateRateLimit(100, 0, 500, 5, 0));
    }

    @Test
    public void circuitBreakerAndErrorDescriptions() {
        assertFalse(SmsSafetyGuard.shouldTripCircuitBreaker(-1)); // Activity.RESULT_OK
        assertTrue(SmsSafetyGuard.shouldTripCircuitBreaker(SmsManager.RESULT_ERROR_GENERIC_FAILURE));
        assertTrue(SmsSafetyGuard.shouldTripCircuitBreaker(SmsManager.RESULT_ERROR_NO_SERVICE));
        assertTrue(SmsSafetyGuard.shouldTripCircuitBreaker(SmsManager.RESULT_ERROR_RADIO_OFF));

        assertTrue(SmsSafetyGuard.describeSmsError(SmsManager.RESULT_ERROR_NO_SERVICE).contains("No cellular"));
        assertTrue(SmsSafetyGuard.describeSmsError(SmsManager.RESULT_ERROR_RADIO_OFF).contains("radio"));
        assertTrue(SmsSafetyGuard.describeSmsError(99999).contains("99999"));
    }

    @Test
    public void isGsm7Text_andParseTargetNumbers() {
        assertTrue(SmsSafetyGuard.isGsm7Text("FWD From +919876543210:\nOTP 123456 €100"));
        assertFalse(SmsSafetyGuard.isGsm7Text("Code `123456`"));
        assertFalse(SmsSafetyGuard.isGsm7Text("📬 SMS from Bank"));

        List<String> parsed = SmsForwarder.parseTargetNumbers("+91 9876543210, +1 555-000-1111; +91 9876543210");
        assertEquals(Arrays.asList("+91 9876543210", "+1 555-000-1111"), parsed);
    }

    private static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(c);
        }
        return sb.toString();
    }
}
