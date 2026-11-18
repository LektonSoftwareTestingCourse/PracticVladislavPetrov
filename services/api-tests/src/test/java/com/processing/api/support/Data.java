package com.processing.api.support;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

public final class Data {
    private static final AtomicInteger STAN = new AtomicInteger(new SecureRandom().nextInt(800000));

    private Data() {
    }

    public static String digits(int length) {
        BigInteger value = new BigInteger(UUID.randomUUID().toString().replace("-", ""), 16);
        return String.format("%0" + length + "d", value.mod(BigInteger.TEN.pow(length)));
    }

    public static String pan() {
        return "400000" + digits(10);
    }

    public static String merchant() {
        return "M" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
    }

    public static Map<String, Object> card(int balance, int daily, int monthly) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("bin", "400000");
        body.put("cardholderName", "VLADISLAV PETROV");
        body.put("currencyCode", "643");
        body.put("dailyLimit", daily);
        body.put("monthlyLimit", monthly);
        body.put("initialBalance", balance);
        return body;
    }

    public static Map<String, Object> authorization(String pan) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mti", "0100");
        body.put("stan", String.format("%06d", STAN.incrementAndGet() % 1000000));
        body.put("pan", pan);
        body.put("processingCode", "000000");
        body.put("amount", 100);
        body.put("currencyCode", "643");
        body.put("transmissionDateTime", Instant.now().toString());
        body.put("terminalId", "T" + digits(7));
        body.put("terminalType", "POS");
        body.put("merchantId", merchant());
        body.put("mcc", "5411");
        body.put("acquirerId", "ACQ001");
        body.put("issuerId", "ISS001");
        return body;
    }

    public static Map<String, Object> transaction() {
        Map<String, Object> body = authorization(pan());
        body.put("id", UUID.randomUUID().toString());
        body.put("rrn", digits(12));
        body.put("authCode", "ABC123");
        body.put("status", "APPROVED");
        body.put("declineReason", null);
        body.put("acquiringFee", 0);
        body.put("processingTimeMs", 1);
        body.put("transmissionDateTime", Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString());
        body.put("createdAt", Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString());
        return body;
    }
}
