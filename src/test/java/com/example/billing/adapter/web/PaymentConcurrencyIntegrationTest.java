package com.example.billing.adapter.web;

import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.DEFAULT_SECRET;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.T0_UNIX;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.createSampleInvoice;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.get;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.postJson;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.postWebhook;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.sign;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.web.PaymentIntegrationTestSupport.Reply;
import com.example.billing.adapter.web.PaymentIntegrationTestSupport.SampleInvoice;
import com.example.billing.adapter.web.StubGatewayServer.StubResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@Tag("no-mutate")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "billing.gateway.initial-backoff=PT0.02S",
                "billing.payments.reconcile-interval=PT1H"
        }
)
@Import(PaymentIntegrationTestConfig.class)
class PaymentConcurrencyIntegrationTest {

    private static final StubGatewayServer STUB = new StubGatewayServer();

    @DynamicPropertySource
    static void gatewayProperties(DynamicPropertyRegistry registry) {
        registry.add("billing.gateway.base-url", STUB::baseUrl);
    }

    @AfterAll
    static void shutdownStub() {
        STUB.close();
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private MutableTestClock clock;

    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void resetState() {
        STUB.reset();
        clock.reset();
        jdbc.sql("DELETE FROM refunds").update();
        jdbc.sql("DELETE FROM payments").update();
        jdbc.sql("DELETE FROM outbox_events").update();
        jdbc.sql("DELETE FROM payment_gateway_events").update();
    }

    @Test
    @Tag("risk-race")
    @Tag("risk-replay")
    @DisplayName("AC-19: concurrent identical/distinct webhooks and reconcile produce single INVOICE_PAID without 5xx")
    void handlesConcurrentWebhooksAndReconciliation() throws Exception {
        // 1) 10 identical evt_1 deliveries
        SampleInvoice s1 = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(201, "{\"chargeId\":\"ch_0\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String p1 = postJson(port, "/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();
        byte[] sameBody = ("{\"eventId\":\"evt_race_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_1\","
                + "\"merchantReference\":\"" + p1 + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        String sameSig = sign(T0_UNIX, sameBody, DEFAULT_SECRET);

        List<Reply> sameReplies = runConcurrently(10, i -> postWebhook(port, sameSig, sameBody, "application/json"));
        assertTrue(sameReplies.stream().noneMatch(r -> r.status() >= 500));
        assertEquals(1L, sameReplies.stream().filter(r -> "APPLIED".equals(r.json().get("outcome").asString())).count());
        assertEquals(9L, sameReplies.stream().filter(r -> "DUPLICATE".equals(r.json().get("outcome").asString())).count());
        assertEquals(1L, countOutbox(s1.invoiceId(), "INVOICE_PAID"));
        assertEquals(1L, countAudit("PAYMENT", p1, "PAYMENT_SUCCEEDED"));

        // 2) 10 distinct eventIds for same payment
        SampleInvoice s2 = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(201, "{\"chargeId\":\"ch_0\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String p2 = postJson(port, "/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"p2\"}")
                .json().get("id").asString();
        List<Reply> distinctReplies = runConcurrently(10, i -> {
            byte[] body = ("{\"eventId\":\"evt_dist_" + i + "\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_2\","
                    + "\"merchantReference\":\"" + p2 + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                    .getBytes(StandardCharsets.UTF_8);
            return postWebhook(port, sign(T0_UNIX, body, DEFAULT_SECRET), body, "application/json");
        });
        assertTrue(distinctReplies.stream().noneMatch(r -> r.status() >= 500));
        assertEquals(1L, distinctReplies.stream().filter(r -> "APPLIED".equals(r.json().get("outcome").asString())).count());
        assertEquals(9L, distinctReplies.stream().filter(r -> "ALREADY_FINAL".equals(r.json().get("outcome").asString())).count());
        assertEquals(1L, countOutbox(s2.invoiceId(), "INVOICE_PAID"));
        assertEquals(1L, countAudit("PAYMENT", p2, "PAYMENT_SUCCEEDED"));

        // 3) Webhook + reconcile concurrently
        SampleInvoice s3 = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(201, "{\"chargeId\":\"ch_0\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String p3 = postJson(port, "/api/invoices/" + s3.invoiceId() + "/payments", "{\"idempotencyKey\":\"p3\"}")
                .json().get("id").asString();
        clock.setInstant(Instant.parse("2027-03-10T12:15:00Z"));
        STUB.setDefaultChargeGet(StubResponse.json(200, "{\"chargeId\":\"ch_rec\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
        String tsNow = String.valueOf(clock.instant().getEpochSecond());
        byte[] whBody = ("{\"eventId\":\"evt_vs_rec\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_wh\","
                + "\"merchantReference\":\"" + p3 + "\",\"occurredAt\":\"2027-03-10T12:14:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        String whSig = sign(tsNow, whBody, DEFAULT_SECRET);

        List<Reply> raceReplies = runConcurrently(2, i -> i == 0
                ? postWebhook(port, whSig, whBody, "application/json")
                : postJson(port, "/api/payments/reconcile", ""));
        assertTrue(raceReplies.stream().noneMatch(r -> r.status() >= 500));
        assertEquals("SUCCEEDED", get(port, "/api/payments/" + p3).json().get("status").asString());
        assertEquals(1L, countOutbox(s3.invoiceId(), "INVOICE_PAID"));
        assertEquals(1L, countAudit("PAYMENT", p3, "PAYMENT_SUCCEEDED"));
    }

    @Test
    @Tag("risk-race")
    @Tag("risk-replay")
    @Tag("risk-money")
    @DisplayName("AC-28: concurrent refunds never exceed payment amount and deduplicate identical keys")
    void boundsConcurrentRefundsAndDeduplicatesIdenticalKeys() throws Exception {
        SampleInvoice s1 = createSampleInvoice(port);
        String p1 = postJson(port, "/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();
        STUB.setDefaultRefundPost(StubResponse.delayed(201, "{\"refundId\":\"re_ok\",\"status\":\"SUCCEEDED\"}", 100L));

        List<Reply> diff = runConcurrently(10, i -> postJson(
                port, "/api/payments/" + p1 + "/refunds",
                "{\"idempotencyKey\":\"ref-" + i + "\",\"amount\":\"20.00\"}"));
        assertTrue(diff.stream().noneMatch(r -> r.status() >= 500));
        assertEquals(6L, diff.stream().filter(r -> r.status() == 201).count());
        assertEquals(4L, diff.stream().filter(r -> r.status() == 422
                && "REFUND_EXCEEDS_PAYMENT".equals(r.json().get("error").asString())).count());
        Reply payAfter = get(port, "/api/payments/" + p1);
        assertEquals("120.00", payAfter.json().get("refundedAmount").asString());
        assertEquals("PARTIALLY_REFUNDED", payAfter.json().get("status").asString());
        java.math.BigDecimal sumActive = jdbc.sql(
                "SELECT COALESCE(SUM(amount), 0) FROM refunds WHERE payment_id = :id AND status IN ('SUCCEEDED', 'PENDING')")
                .param("id", p1).query(java.math.BigDecimal.class).single();
        assertEquals(0, sumActive.compareTo(new java.math.BigDecimal("120.00")));

        SampleInvoice s2 = createSampleInvoice(port);
        STUB.reset();
        String p2 = postJson(port, "/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"p2\"}")
                .json().get("id").asString();
        STUB.setDefaultRefundPost(StubResponse.delayed(201, "{\"refundId\":\"re_same\",\"status\":\"SUCCEEDED\"}", 100L));

        List<Reply> same = runConcurrently(10, i -> postJson(
                port, "/api/payments/" + p2 + "/refunds", "{\"idempotencyKey\":\"ref-x\",\"amount\":\"20.00\"}"));
        assertTrue(same.stream().noneMatch(r -> r.status() >= 500));
        assertEquals(1, STUB.requests("POST", "/v1/refunds").size());
        assertEquals(1, get(port, "/api/payments/" + p2 + "/refunds").json().size());
        assertEquals(9L, same.stream().filter(r -> r.status() == 200 && r.json().get("replayed").asBoolean()).count());
    }

    @Test
    @Tag("risk-race")
    @Tag("risk-replay")
    @DisplayName("AC-29: concurrent payments and manual pay/void races allow exactly one winner without 5xx")
    void enforcesSingleWinnerUnderConcurrentPaymentsAndManualActions() throws Exception {
        // 1) 10 concurrent different keys
        SampleInvoice s1 = createSampleInvoice(port);
        STUB.setDefaultChargePost(StubResponse.delayed(201, "{\"chargeId\":\"ch_1\",\"status\":\"SUCCEEDED\",\"declineCode\":null}", 200L));
        List<Reply> diff = runConcurrently(10, i -> postJson(
                port, "/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-" + i + "\"}"));
        assertTrue(diff.stream().noneMatch(r -> r.status() >= 500));
        assertEquals(1, STUB.requests("POST", "/v1/charges").size());
        assertEquals(1L, diff.stream().filter(r -> r.status() == 201).count());
        assertEquals(9L, diff.stream().filter(r -> r.status() == 409 || r.status() == 422).count());
        assertEquals(1L, countOutbox(s1.invoiceId(), "INVOICE_PAID"));

        // 2) 10 concurrent identical keys
        STUB.reset();
        SampleInvoice s2 = createSampleInvoice(port);
        STUB.setDefaultChargePost(StubResponse.delayed(201, "{\"chargeId\":\"ch_2\",\"status\":\"SUCCEEDED\",\"declineCode\":null}", 200L));
        List<Reply> same = runConcurrently(10, i -> postJson(
                port, "/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}"));
        assertTrue(same.stream().noneMatch(r -> r.status() >= 500));
        assertEquals(1, STUB.requests("POST", "/v1/charges").size());
        assertEquals(1, get(port, "/api/invoices/" + s2.invoiceId() + "/payments").json().size());
        assertEquals(9L, same.stream().filter(r -> r.status() == 200 && r.json().get("replayed").asBoolean()).count());

        // 3) 20 rounds racing payment with manual pay, and 20 rounds racing payment with void
        STUB.setDefaultChargePost(StubResponse.delayed(201, "{\"chargeId\":\"ch_r\",\"status\":\"SUCCEEDED\",\"declineCode\":null}", 30L));
        for (int round = 0; round < 20; round++) {
            SampleInvoice sp = createSampleInvoice(port);
            List<Reply> payRace = runConcurrently(2, i -> i == 0
                    ? postJson(port, "/api/invoices/" + sp.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                    : postJson(port, "/api/invoices/" + sp.invoiceId() + "/pay", ""));
            assertTrue(payRace.stream().noneMatch(r -> r.status() >= 500));
            assertTrue((payRace.get(0).status() == 201 && (payRace.get(1).status() == 409 || payRace.get(1).status() == 422))
                    || (payRace.get(1).status() == 200 && payRace.get(0).status() == 422));
            assertTrue(countOutbox(sp.invoiceId(), "INVOICE_PAID") <= 1L);

            SampleInvoice sv = createSampleInvoice(port);
            List<Reply> voidRace = runConcurrently(2, i -> i == 0
                    ? postJson(port, "/api/invoices/" + sv.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                    : postJson(port, "/api/invoices/" + sv.invoiceId() + "/void", ""));
            assertTrue(voidRace.stream().noneMatch(r -> r.status() >= 500));
            assertTrue((voidRace.get(0).status() == 201 && (voidRace.get(1).status() == 409 || voidRace.get(1).status() == 422))
                    || (voidRace.get(1).status() == 200 && voidRace.get(0).status() == 422));
            assertTrue(countOutbox(sv.invoiceId(), "INVOICE_PAID") <= 1L);
        }
    }

    @FunctionalInterface
    private interface IndexedCall {
        Reply run(int index) throws Exception;
    }

    private static List<Reply> runConcurrently(int threads, IndexedCall call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Reply>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                Callable<Reply> task = () -> {
                    ready.countDown();
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return call.run(idx);
                };
                futures.add(pool.submit(task));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            List<Reply> results = new ArrayList<>(threads);
            for (Future<Reply> f : futures) {
                results.add(f.get(15, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private long countOutbox(String aggregateId, String eventType) {
        return jdbc.sql("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = :id AND event_type = :type")
                .param("id", aggregateId).param("type", eventType).query(Long.class).single();
    }

    private long countAudit(String entityType, String entityId, String eventType) {
        return jdbc.sql("SELECT COUNT(*) FROM audit_events WHERE entity_type = :et AND entity_id = :id AND event_type = :ev")
                .param("et", entityType).param("id", entityId).param("ev", eventType).query(Long.class).single();
    }
}
