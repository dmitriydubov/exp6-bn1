package com.example.billing.application;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies Gateway-Signature headers (timestamp freshness and constant-time HMAC-SHA256 over raw body bytes).
 */
public class WebhookSignatureVerifier {

    private static final int MAX_HEADER_LENGTH = 152;
    private static final Pattern HEADER_PATTERN = Pattern.compile("^t=([0-9]{1,18}),v1=([^,\\s]{1,128})$");
    private static final HexFormat HEX = HexFormat.of();

    private final WebhookSettings settings;
    private final Clock clock;

    public WebhookSignatureVerifier(WebhookSettings settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.length() > MAX_HEADER_LENGTH) {
            throw BillingException.unauthorized("INVALID_SIGNATURE", "Gateway-Signature");
        }
        Matcher matcher = HEADER_PATTERN.matcher(signatureHeader);
        if (!matcher.matches()) {
            throw BillingException.unauthorized("INVALID_SIGNATURE", "Gateway-Signature");
        }
        String timestampRaw = matcher.group(1);
        String providedSignature = matcher.group(2);
        verifyFreshness(timestampRaw);
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        String expectedSignature = computeHmacHex(timestampRaw, body, settings.webhookSecret());
        boolean equal = MessageDigest.isEqual(
                expectedSignature.getBytes(StandardCharsets.UTF_8),
                providedSignature.getBytes(StandardCharsets.UTF_8)
        );
        if (!equal) {
            throw BillingException.unauthorized("INVALID_SIGNATURE", "v1");
        }
    }

    private void verifyFreshness(String timestampRaw) {
        long timestampSeconds = Long.parseLong(timestampRaw);
        Instant now = clock.instant();
        Duration tolerance = settings.signatureTolerance();
        BigInteger diffSeconds = BigInteger.valueOf(now.getEpochSecond())
                .subtract(BigInteger.valueOf(timestampSeconds));
        BigInteger quickBound = BigInteger.valueOf(tolerance.getSeconds()).add(BigInteger.ONE);
        if (diffSeconds.abs().compareTo(quickBound) > 0) {
            throw BillingException.unauthorized("STALE_SIGNATURE", "t");
        }
        Duration delta = Duration.ofSeconds(diffSeconds.longValueExact(), now.getNano()).abs();
        if (delta.compareTo(tolerance) > 0) {
            throw BillingException.unauthorized("STALE_SIGNATURE", "t");
        }
    }

    private static String computeHmacHex(String timestampRaw, byte[] rawBody, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(timestampRaw.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            mac.update(rawBody);
            return HEX.formatHex(mac.doFinal());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }
}
