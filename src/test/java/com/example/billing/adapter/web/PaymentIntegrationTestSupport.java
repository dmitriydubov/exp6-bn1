package com.example.billing.adapter.web;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared HTTP client, fixture creation, and webhook signing utilities for integration tests.
 */
final class PaymentIntegrationTestSupport {

    static final HttpClient CLIENT = HttpClient.newHttpClient();
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String DEFAULT_SECRET = "local-dev-secret";
    static final String T0_UNIX = "1804680000";

    record Reply(int status, String rawBody, JsonNode json) {
    }

    record SampleInvoice(String accountId, String subscriptionId, String invoiceId) {
    }

    private PaymentIntegrationTestSupport() {
    }

    static SampleInvoice createSampleInvoice(int port) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        String planCode = "PAY_M_" + suffix;
        Reply plan = postJson(port, "/api/plans",
                "{\"code\":\"" + planCode + "\",\"name\":\"Pay Monthly\",\"tier\":\"GROWTH\","
                + "\"cycle\":\"MONTHLY\",\"basePrice\":\"60.25\",\"includedUnits\":100,\"overageUnitPrice\":\"0.10\"}");
        assertEquals(201, plan.status());

        Reply account = postJson(port, "/api/accounts",
                "{\"externalRef\":\"org-" + suffix + "\",\"name\":\"Org " + suffix + "\"}");
        assertEquals(201, account.status());
        String accountId = account.json().get("id").asString();

        Reply sub = postJson(port, "/api/subscriptions",
                "{\"accountId\":\"" + accountId + "\",\"planCode\":\"" + planCode + "\",\"seats\":2,\"startDate\":\"2027-03-01\"}");
        assertEquals(201, sub.status());
        String subId = sub.json().get("subscription").get("id").asString();
        String invId = sub.json().get("initialInvoice").get("id").asString();
        return new SampleInvoice(accountId, subId, invId);
    }

    static Reply get(int port, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .GET()
                .build();
        return send(req);
    }

    static Reply postJson(int port, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return send(req);
    }

    static Reply postWebhook(int port, String signatureHeader, byte[] rawBody, String contentType) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/payment-gateway/webhooks"));
        if (signatureHeader != null) {
            builder.header("Gateway-Signature", signatureHeader);
        }
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        HttpRequest req = builder.POST(HttpRequest.BodyPublishers.ofByteArray(rawBody)).build();
        return send(req);
    }

    static String sign(String timestamp, byte[] rawBody, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(timestamp.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            mac.update(rawBody);
            return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static Reply send(HttpRequest req) throws Exception {
        HttpResponse<String> response = CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode parsed = null;
        if (response.body() != null && !response.body().isBlank()) {
            try {
                parsed = JSON.readTree(response.body());
            } catch (Exception ignored) {
                parsed = null;
            }
        }
        return new Reply(response.statusCode(), response.body(), parsed);
    }
}
