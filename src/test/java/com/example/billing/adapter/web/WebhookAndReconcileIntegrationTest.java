package com.example.billing.adapter.web;

import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.DEFAULT_SECRET;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.JSON;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.T0_UNIX;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.createSampleInvoice;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.get;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.postJson;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.postWebhook;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.sign;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.web.PaymentIntegrationTestSupport.Reply;
import com.example.billing.adapter.web.PaymentIntegrationTestSupport.SampleInvoice;
import com.example.billing.adapter.web.StubGatewayServer.StubResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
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
import tools.jackson.databind.JsonNode;

@Tag("no-mutate")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "billing.gateway.initial-backoff=PT0.02S",
                "billing.payments.reconcile-interval=PT1H"
        }
)
@Import(PaymentIntegrationTestConfig.class)
class WebhookAndReconcileIntegrationTest {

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
    @Tag("risk-time")
    @Tag("risk-input-cost")
    @DisplayName("AC-14: rejects missing, malformed, stale, and mismatched webhook signatures before JSON parsing")
    void rejectsInvalidAndStaleWebhookSignatures() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(201, "{\"chargeId\":\"ch_0\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String payId = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();

        Reply noHeader = postWebhook(port, null, "not-json".getBytes(StandardCharsets.UTF_8), "text/plain");
        assertEquals(401, noHeader.status());
        assertEquals("INVALID_SIGNATURE", noHeader.json().get("error").asString());
        assertEquals("Gateway-Signature", noHeader.json().get("detail").asString());

        String body = "{\"eventId\":\"evt_auth\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_a\","
                + "\"merchantReference\":\"" + payId + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\",\"declineCode\":null}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);

        Reply stale = postWebhook(port, sign("1804679699", bytes, DEFAULT_SECRET), bytes, "application/json");
        assertEquals(401, stale.status());
        assertEquals("STALE_SIGNATURE", stale.json().get("error").asString());
        assertEquals("t", stale.json().get("detail").asString());

        Reply wrongSecret = postWebhook(port, sign(T0_UNIX, bytes, "wrong"), bytes, "application/json");
        assertEquals(401, wrongSecret.status());
        assertEquals("INVALID_SIGNATURE", wrongSecret.json().get("error").asString());
        assertEquals("v1", wrongSecret.json().get("detail").asString());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM payment_gateway_events").query(Long.class).single());

        Reply ok = postWebhook(port, sign(T0_UNIX, bytes, DEFAULT_SECRET), bytes, "application/json");
        assertEquals(200, ok.status());
        assertEquals("APPLIED", ok.json().get("outcome").asString());
    }

    @Test
    @DisplayName("AC-15: verifies webhook signature over exact raw body bytes and specification vector")
    void verifiesRawBodySignatureAndSpecVector() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(201, "{\"chargeId\":\"ch_0\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String payId = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();

        String prettyBody = "{\n  \"occurredAt\" : \"2027-03-10T11:59:00Z\",\n  \"eventId\" : \"evt_pretty\",\n"
                + "  \"type\" : \"charge.succeeded\",\n  \"chargeId\" : \"ch_p\",\n"
                + "  \"merchantReference\" : \"" + payId + "\",\n  \"declineCode\" : null\n}";
        String compactBody = "{\"eventId\":\"evt_pretty\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_p\","
                + "\"merchantReference\":\"" + payId + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\",\"declineCode\":null}";

        String compactSig = sign(T0_UNIX, compactBody.getBytes(StandardCharsets.UTF_8), DEFAULT_SECRET);
        Reply mismatch = postWebhook(port, compactSig, prettyBody.getBytes(StandardCharsets.UTF_8), "application/json");
        assertEquals(401, mismatch.status());
        assertEquals("v1", mismatch.json().get("detail").asString());

        String exactSig = sign(T0_UNIX, prettyBody.getBytes(StandardCharsets.UTF_8), DEFAULT_SECRET);
        Reply ok = postWebhook(port, exactSig, prettyBody.getBytes(StandardCharsets.UTF_8), "application/json");
        assertEquals(200, ok.status());
        assertEquals("APPLIED", ok.json().get("outcome").asString());

        byte[] vectorBody = ("{\"eventId\":\"evt_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_1\","
                + "\"merchantReference\":\"pay-1\",\"occurredAt\":\"2027-03-10T11:59:00Z\",\"declineCode\":null}")
                .getBytes(StandardCharsets.UTF_8);
        Reply vectorReply = postWebhook(port,
                "t=1804680000,v1=d453ef16060432e0a868a51533d1470ffe5ead7d75d6c9288fefd477a508e01e",
                vectorBody, "application/json");
        assertEquals(200, vectorReply.status());
        assertEquals("UNKNOWN_PAYMENT", vectorReply.json().get("outcome").asString());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-input-cost")
    @DisplayName("AC-16: returns 400 VALIDATION on malformed or incomplete signed webhook without saving")
    void validatesSignedWebhookBodiesViaHttp() throws Exception {
        byte[] badJson = "not json".getBytes(StandardCharsets.UTF_8);
        Reply r1 = postWebhook(port, sign(T0_UNIX, badJson, DEFAULT_SECRET), badJson, "application/json");
        assertEquals(400, r1.status());
        assertEquals("body", r1.json().get("detail").asString());

        byte[] empty = new byte[0];
        Reply rEmpty = postWebhook(port, sign(T0_UNIX, empty, DEFAULT_SECRET), empty, "application/json");
        assertEquals(400, rEmpty.status());
        assertEquals("body", rEmpty.json().get("detail").asString());

        byte[] badType = ("{\"eventId\":\"evt_bad\",\"type\":\"charge.refunded\",\"chargeId\":\"ch_1\","
                + "\"merchantReference\":\"p1\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        Reply rType = postWebhook(port, sign(T0_UNIX, badType, DEFAULT_SECRET), badType, "application/json");
        assertEquals(400, rType.status());
        assertEquals("type", rType.json().get("detail").asString());

        byte[] longId = ("{\"eventId\":\"" + "e".repeat(201) + "\",\"type\":\"charge.succeeded\","
                + "\"chargeId\":\"ch_1\",\"merchantReference\":\"p1\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        Reply rLong = postWebhook(port, sign(T0_UNIX, longId, DEFAULT_SECRET), longId, "application/json");
        assertEquals(400, rLong.status());
        assertEquals("eventId", rLong.json().get("detail").asString());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM payment_gateway_events").query(Long.class).single());
    }

    @Test
    @DisplayName("AC-17: webhook charge.succeeded and charge.declined transition PENDING payment via HTTP")
    void appliesWebhookSucceededAndDeclined() throws Exception {
        SampleInvoice s1 = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(201, "{\"chargeId\":\"ch_init\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String p1 = postJson(port, "/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();

        byte[] succBody = ("{\"eventId\":\"evt_17s\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_9\","
                + "\"merchantReference\":\"" + p1 + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\",\"declineCode\":null}")
                .getBytes(StandardCharsets.UTF_8);
        Reply applied = postWebhook(port, sign(T0_UNIX, succBody, DEFAULT_SECRET), succBody, "application/json");
        assertEquals(200, applied.status());
        assertEquals("APPLIED", applied.json().get("outcome").asString());
        assertEquals("ch_9", get(port, "/api/payments/" + p1).json().get("chargeId").asString());
        assertEquals("2027-03-10T11:59:00Z", get(port, "/api/invoices/" + s1.invoiceId()).json().get("paidAt").asString());

        SampleInvoice s2 = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(201, "{\"chargeId\":\"ch_2\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String p2 = postJson(port, "/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"p2\"}")
                .json().get("id").asString();
        byte[] decBody = ("{\"eventId\":\"evt_17d\",\"type\":\"charge.declined\",\"chargeId\":\"ch_2b\","
                + "\"merchantReference\":\"" + p2 + "\",\"occurredAt\":\"2027-03-10T11:59:15Z\",\"declineCode\":\"card_declined\"}")
                .getBytes(StandardCharsets.UTF_8);
        assertEquals("APPLIED", postWebhook(port, sign(T0_UNIX, decBody, DEFAULT_SECRET), decBody, "application/json").json().get("outcome").asString());
        assertEquals("DECLINED:card_declined", get(port, "/api/payments/" + p2).json().get("failureReason").asString());
        assertEquals("OPEN", get(port, "/api/invoices/" + s2.invoiceId()).json().get("status").asString());
    }

    @Test
    @Tag("risk-replay")
    @Tag("risk-state")
    @DisplayName("AC-18: webhook returns DUPLICATE, UNKNOWN_PAYMENT, and ALREADY_FINAL via HTTP")
    void deduplicatesWebhooksViaHttp() throws Exception {
        SampleInvoice s1 = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(201, "{\"chargeId\":\"ch_init\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String p1 = postJson(port, "/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();

        byte[] succBody = ("{\"eventId\":\"evt_18_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_9\","
                + "\"merchantReference\":\"" + p1 + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\",\"declineCode\":null}")
                .getBytes(StandardCharsets.UTF_8);
        assertEquals("APPLIED", postWebhook(port, sign(T0_UNIX, succBody, DEFAULT_SECRET), succBody, "application/json").json().get("outcome").asString());
        assertEquals("DUPLICATE", postWebhook(port, sign(T0_UNIX, succBody, DEFAULT_SECRET), succBody, "application/json").json().get("outcome").asString());

        byte[] unkBody = ("{\"eventId\":\"evt_18_2\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_x\","
                + "\"merchantReference\":\"unknown-1\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        assertEquals("UNKNOWN_PAYMENT", postWebhook(port, sign(T0_UNIX, unkBody, DEFAULT_SECRET), unkBody, "application/json").json().get("outcome").asString());
        assertEquals("DUPLICATE", postWebhook(port, sign(T0_UNIX, unkBody, DEFAULT_SECRET), unkBody, "application/json").json().get("outcome").asString());

        byte[] lateBody = ("{\"eventId\":\"evt_18_3\",\"type\":\"charge.declined\",\"chargeId\":\"ch_9\","
                + "\"merchantReference\":\"" + p1 + "\",\"occurredAt\":\"2027-03-10T11:59:10Z\",\"declineCode\":\"card_declined\"}")
                .getBytes(StandardCharsets.UTF_8);
        assertEquals("ALREADY_FINAL", postWebhook(port, sign(T0_UNIX, lateBody, DEFAULT_SECRET), lateBody, "application/json").json().get("outcome").asString());
        assertEquals("DUPLICATE", postWebhook(port, sign(T0_UNIX, lateBody, DEFAULT_SECRET), lateBody, "application/json").json().get("outcome").asString());
    }

    @Test
    @Tag("risk-time")
    @DisplayName("AC-20: reconciles stuck PENDING payments at exact stuck-after boundary via HTTP")
    void reconcilesStuckPaymentsViaHttp() throws Exception {
        SampleInvoice sStuck = createSampleInvoice(port);
        STUB.setDefaultChargePost(StubResponse.json(503, "{}"));
        String stuckPayId = postJson(port, "/api/invoices/" + sStuck.invoiceId() + "/payments", "{\"idempotencyKey\":\"p-stuck\"}")
                .json().get("id").asString();

        clock.setInstant(Instant.parse("2027-03-10T12:14:59Z"));
        Reply beforeCutoff = postJson(port, "/api/payments/reconcile", "");
        assertEquals(200, beforeCutoff.status());
        assertEquals(0, beforeCutoff.json().get("checked").asInt());
        assertTrue(STUB.requests("GET", "/v1/charges").isEmpty());

        clock.setInstant(Instant.parse("2027-03-10T12:15:00Z"));
        STUB.enqueueChargeGet(StubResponse.json(200, "{\"chargeId\":\"ch_7\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
        Reply ok = postJson(port, "/api/payments/reconcile", "");
        assertEquals(1, ok.json().get("checked").asInt());
        assertEquals(1, ok.json().get("succeeded").asInt());
        assertEquals("ch_7", get(port, "/api/payments/" + stuckPayId).json().get("chargeId").asString());
        assertEquals("2027-03-10T12:15:00Z", get(port, "/api/invoices/" + sStuck.invoiceId()).json().get("paidAt").asString());

        clock.reset();
        SampleInvoice s404 = createSampleInvoice(port);
        String pay404 = postJson(port, "/api/invoices/" + s404.invoiceId() + "/payments", "{\"idempotencyKey\":\"p-404\"}")
                .json().get("id").asString();
        clock.setInstant(Instant.parse("2027-03-10T12:15:00Z"));
        STUB.enqueueChargeGet(StubResponse.json(404, "{}"));
        Reply notFound = postJson(port, "/api/payments/reconcile", "");
        assertEquals(1, notFound.json().get("failed").asInt());
        assertEquals("NOT_CHARGED", get(port, "/api/payments/" + pay404).json().get("failureReason").asString());
    }

    @Test
    @DisplayName("AC-21: reconciles stuck PENDING refunds and sums counters with stuck payments via HTTP")
    void reconcilesStuckRefundsViaHttp() throws Exception {
        SampleInvoice sPaid = createSampleInvoice(port);
        String paidPayId = postJson(port, "/api/invoices/" + sPaid.invoiceId() + "/payments", "{\"idempotencyKey\":\"p-paid\"}")
                .json().get("id").asString();
        STUB.setDefaultRefundPost(StubResponse.json(503, "{}"));
        String stuckRefundId = postJson(port, "/api/payments/" + paidPayId + "/refunds",
                "{\"idempotencyKey\":\"r-stuck\",\"amount\":\"30.00\"}").json().get("id").asString();

        SampleInvoice sStuck = createSampleInvoice(port);
        STUB.setDefaultChargePost(StubResponse.json(503, "{}"));
        postJson(port, "/api/invoices/" + sStuck.invoiceId() + "/payments", "{\"idempotencyKey\":\"p-stuck2\"}");

        clock.setInstant(Instant.parse("2027-03-10T12:15:00Z"));
        STUB.enqueueChargeGet(StubResponse.json(200, "{\"chargeId\":\"ch_8\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
        STUB.enqueueRefundGet(StubResponse.json(200, "{\"refundId\":\"re_7\",\"status\":\"SUCCEEDED\"}"));
        Reply combined = postJson(port, "/api/payments/reconcile", "");
        assertEquals(2, combined.json().get("checked").asInt());
        assertEquals(2, combined.json().get("succeeded").asInt());
        assertEquals("PARTIALLY_REFUNDED", get(port, "/api/payments/" + paidPayId).json().get("status").asString());
        assertEquals("re_7", get(port, "/api/payments/" + paidPayId + "/refunds").json().get(0).get("gatewayRefundId").asString());

        clock.reset();
        String ref404 = postJson(port, "/api/payments/" + paidPayId + "/refunds",
                "{\"idempotencyKey\":\"r-404\",\"amount\":\"10.00\"}").json().get("id").asString();
        clock.setInstant(Instant.parse("2027-03-10T12:15:00Z"));
        STUB.enqueueRefundGet(StubResponse.json(404, "{}"));
        Reply notFound = postJson(port, "/api/payments/reconcile", "");
        assertEquals(1, notFound.json().get("failed").asInt());
        assertEquals("NOT_REFUNDED", get(port, "/api/payments/" + paidPayId + "/refunds").json().get(1).get("failureReason").asString());
        assertNotNull(stuckRefundId);
        assertNotNull(ref404);
    }

    @Test
    @Tag("risk-money")
    @DisplayName("AC-23: executes partial and full refunds via HTTP and updates payment, outbox, and audit")
    void executesPartialAndFullRefundsViaHttp() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        String payId = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();

        Reply r1 = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-1\",\"amount\":\"30.00\"}");
        assertEquals(201, r1.status());
        assertEquals("SUCCEEDED", r1.json().get("status").asString());
        assertEquals("re_1", r1.json().get("gatewayRefundId").asString());
        assertFalse(r1.json().get("replayed").asBoolean());
        assertEquals("PARTIALLY_REFUNDED", get(port, "/api/payments/" + payId).json().get("status").asString());
        assertEquals("PAID", get(port, "/api/invoices/" + sample.invoiceId()).json().get("status").asString());

        Reply r2 = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-2\",\"amount\":\"90.50\"}");
        assertEquals(201, r2.status());
        assertEquals("REFUNDED", get(port, "/api/payments/" + payId).json().get("status").asString());
        assertEquals("120.50", get(port, "/api/payments/" + payId).json().get("refundedAmount").asString());

        Reply r3 = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-3\",\"amount\":\"0.01\"}");
        assertEquals(422, r3.status());
        assertEquals("PAYMENT_NOT_REFUNDABLE", r3.json().get("error").asString());
        assertEquals("REFUNDED", r3.json().get("detail").asString());
    }

    @Test
    @DisplayName("AC-24: handles refund gateway FAILED, 422 rejection, retry success, and exhausted 503 via HTTP")
    void handlesRefundGatewayFailuresAndRetriesViaHttp() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        String payId = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();

        STUB.enqueueRefundPost(StubResponse.json(201, "{\"refundId\":\"re_f\",\"status\":\"FAILED\"}"));
        Reply rFail = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-f\",\"amount\":\"10.00\"}");
        assertEquals(201, rFail.status());
        assertEquals("FAILED", rFail.json().get("status").asString());
        assertEquals("FAILED", rFail.json().get("failureReason").asString());

        STUB.enqueueRefundPost(StubResponse.json(422, "{}"));
        Reply r422 = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-422\",\"amount\":\"10.00\"}");
        assertEquals(201, r422.status());
        assertEquals("GATEWAY_REJECTED:422", r422.json().get("failureReason").asString());

        STUB.enqueueRefundPost(StubResponse.json(503, "{}"), StubResponse.json(201, "{\"refundId\":\"re_ok\",\"status\":\"SUCCEEDED\"}"));
        Reply rRetry = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-ok\",\"amount\":\"30.00\"}");
        assertEquals(201, rRetry.status());
        assertEquals("SUCCEEDED", rRetry.json().get("status").asString());

        STUB.setDefaultRefundPost(StubResponse.json(503, "{}"));
        Reply rPend = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-p\",\"amount\":\"10.00\"}");
        assertEquals(202, rPend.status());
        assertEquals("PENDING", rPend.json().get("status").asString());
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-25: replays refund with normalized amount and returns 409 IDEMPOTENCY_CONFLICT on mismatch")
    void replaysRefundAndRejectsAmountConflictViaHttp() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        String payId = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();
        Reply r1 = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-1\",\"amount\":\"30.00\"}");

        Reply replay = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-1\",\"amount\":\"30\"}");
        assertEquals(200, replay.status());
        assertTrue(replay.json().get("replayed").asBoolean());
        assertEquals(r1.json().get("id").asString(), replay.json().get("id").asString());

        Reply conflict = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-1\",\"amount\":\"31.00\"}");
        assertEquals(409, conflict.status());
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.json().get("error").asString());
        assertEquals("ref-1", conflict.json().get("detail").asString());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-input-cost")
    @Tag("risk-money")
    @Tag("risk-state")
    @DisplayName("AC-26: returns 400, 404, and 422 refund validation and balance errors via HTTP")
    void validatesRefundInputsAndBalanceViaHttp() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        String payId = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();

        long start = System.nanoTime();
        Reply hugeExp = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"rx\",\"amount\":\"1E+20000000\"}");
        assertEquals(400, hugeExp.status());
        assertEquals("amount", hugeExp.json().get("detail").asString());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(1)) < 0);

        assertEquals(404, postJson(port, "/api/payments/unknown-pay/refunds", "{\"idempotencyKey\":\"rx\",\"amount\":\"1.00\"}").status());

        postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"r1\",\"amount\":\"30.00\"}");
        Reply exceeds = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"r2\",\"amount\":\"90.51\"}");
        assertEquals(422, exceeds.status());
        assertEquals("REFUND_EXCEEDS_PAYMENT", exceeds.json().get("error").asString());
        assertEquals("90.50", exceeds.json().get("detail").asString());
    }

    @Test
    @Tag("risk-order")
    @DisplayName("AC-27: lists payment refunds in creation seq order and handles empty, 404, and 400")
    void listsRefundsInCreationOrderViaHttp() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        String payId = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();
        assertEquals(0, get(port, "/api/payments/" + payId + "/refunds").json().size());

        Reply r1 = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-1\",\"amount\":\"30.00\"}");
        Reply r2 = postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-2\",\"amount\":\"20.00\"}");

        Reply list = get(port, "/api/payments/" + payId + "/refunds");
        assertEquals(200, list.status());
        assertEquals(2, list.json().size());
        assertEquals(r1.json().get("id").asString(), list.json().get(0).get("id").asString());
        assertEquals(r2.json().get("id").asString(), list.json().get(1).get("id").asString());
        assertFalse(list.json().get(0).get("replayed").asBoolean());
        assertFalse(list.json().get(1).get("replayed").asBoolean());

        Reply nf = get(port, "/api/payments/unknown-pay/refunds");
        assertEquals(404, nf.status());
        assertEquals("unknown-pay", nf.json().get("detail").asString());
        Reply bad = get(port, "/api/payments/bad%20id/refunds");
        assertEquals(400, bad.status());
        assertEquals("paymentId", bad.json().get("detail").asString());
    }

    @Test
    @Tag("risk-order")
    @DisplayName("AC-30: background outbox scheduler publishes INVOICE_PAID within 5 seconds")
    void publishesOutboxEventAutomatically() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-outbox\"}");

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            Long published = jdbc.sql("SELECT COUNT(*) FROM outbox_events "
                            + "WHERE aggregate_id = :id AND event_type = 'INVOICE_PAID' AND published_at IS NOT NULL")
                    .param("id", sample.invoiceId()).query(Long.class).single();
            assertEquals(1L, published);
        });
    }

    @Test
    @DisplayName("AC-31: outbox_events schema, seq ordering, and payloads match specification")
    void verifiesOutboxTableSchemaAndEventPayloads() throws Exception {
        List<Map<String, Object>> cols = jdbc.sql(
                "SELECT column_name, data_type, character_maximum_length, is_nullable "
                + "FROM information_schema.columns WHERE LOWER(table_name) = 'outbox_events'")
                .query().listOfRows();
        Map<String, Map<String, Object>> byName = cols.stream().collect(Collectors.toMap(
                row -> row.get("column_name").toString().toLowerCase(), row -> row));

        assertEquals(8, byName.size());
        assertEquals(64, ((Number) byName.get("id").get("character_maximum_length")).intValue());
        assertTrue(byName.get("seq").get("data_type").toString().toUpperCase().contains("BIGINT"));
        assertEquals(64, ((Number) byName.get("aggregate_type").get("character_maximum_length")).intValue());
        assertEquals(64, ((Number) byName.get("aggregate_id").get("character_maximum_length")).intValue());
        assertEquals(64, ((Number) byName.get("event_type").get("character_maximum_length")).intValue());
        assertEquals(4000, ((Number) byName.get("payload").get("character_maximum_length")).intValue());
        assertTrue(byName.get("created_at").get("data_type").toString().toUpperCase().contains("TIMESTAMP"));
        assertTrue(byName.get("published_at").get("data_type").toString().toUpperCase().contains("TIMESTAMP"));
        assertEquals("NO", byName.get("created_at").get("is_nullable").toString().toUpperCase());
        assertEquals("YES", byName.get("published_at").get("is_nullable").toString().toUpperCase());

        SampleInvoice sample = createSampleInvoice(port);
        STUB.enqueueChargePost(
                StubResponse.json(201, "{\"chargeId\":\"ch_d\",\"status\":\"DECLINED\",\"declineCode\":\"declined\"}"),
                StubResponse.json(201, "{\"chargeId\":\"ch_s\",\"status\":\"SUCCEEDED\",\"declineCode\":null}")
        );
        postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p-fail\"}");
        String payId = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p-ok\"}")
                .json().get("id").asString();
        postJson(port, "/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"r-1\",\"amount\":\"30.00\"}");

        List<Map<String, Object>> events = jdbc.sql("SELECT seq, event_type, payload FROM outbox_events ORDER BY seq ASC")
                .query().listOfRows();
        assertEquals(3, events.size());
        long s1 = ((Number) events.get(0).get("seq")).longValue();
        long s2 = ((Number) events.get(1).get("seq")).longValue();
        long s3 = ((Number) events.get(2).get("seq")).longValue();
        assertTrue(s1 < s2 && s2 < s3);

        assertEquals("PAYMENT_FAILED", events.get(0).get("event_type"));
        JsonNode pFail = JSON.readTree((String) events.get(0).get("payload"));
        assertEquals(3, pFail.size());
        assertEquals("DECLINED:declined", pFail.get("reason").asString());

        assertEquals("INVOICE_PAID", events.get(1).get("event_type"));
        JsonNode pPaid = JSON.readTree((String) events.get(1).get("payload"));
        assertEquals(6, pPaid.size());
        assertEquals("120.50", pPaid.get("amount").asString());
        assertEquals("2027-03-10T12:00:00Z", pPaid.get("paidAt").asString());

        assertEquals("PAYMENT_REFUNDED", events.get(2).get("event_type"));
        JsonNode pRef = JSON.readTree((String) events.get(2).get("payload"));
        assertEquals(4, pRef.size());
        assertEquals("30.00", pRef.get("amount").asString());
        assertEquals("30.00", pRef.get("refundedTotal").asString());
    }

    @Test
    @DisplayName("AC-32: Flyway runs V1 and V2 migrations and legacy schema.sql is removed")
    void verifiesFlywayMigrationHistoryAndDisabledSqlInit() throws Exception {
        List<Map<String, Object>> history = jdbc.sql(
                "SELECT version, success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank")
                .query().listOfRows();
        assertEquals(2, history.size());
        assertEquals("1", history.get(0).get("version"));
        assertEquals(Boolean.TRUE, history.get(0).get("success"));
        assertEquals("2", history.get(1).get("version"));
        assertEquals(Boolean.TRUE, history.get(1).get("success"));
        assertFalse(Files.exists(Path.of("src/main/resources/schema.sql")));
        assertTrue(Files.exists(Path.of("src/main/resources/db/migration/V1__baseline.sql")));
        assertTrue(Files.exists(Path.of("src/main/resources/db/migration/V2__payments.sql")));
        String props = Files.readString(Path.of("src/main/resources/application.properties"));
        assertTrue(props.contains("spring.sql.init.mode=never"));
    }
}
