package com.example.billing.adapter.web;

import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.JSON;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.createSampleInvoice;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.get;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.postJson;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.web.PaymentIntegrationTestConfig.GatewayTxMonitor;
import com.example.billing.adapter.web.PaymentIntegrationTestSupport.Reply;
import com.example.billing.adapter.web.PaymentIntegrationTestSupport.SampleInvoice;
import com.example.billing.adapter.web.StubGatewayServer.RecordedRequest;
import com.example.billing.adapter.web.StubGatewayServer.StubResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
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
                "billing.payments.reconcile-interval=PT1H",
                "billing.gateway.read-timeout=PT5S"
        }
)
@Import(PaymentIntegrationTestConfig.class)
class PaymentGatewayIntegrationTest {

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

    @Autowired
    private DataSource dataSource;

    @Autowired
    private GatewayTxMonitor txMonitor;

    @BeforeEach
    void resetState() {
        STUB.reset();
        clock.reset();
        txMonitor.reset();
        jdbc.sql("DELETE FROM refunds").update();
        jdbc.sql("DELETE FROM payments").update();
        jdbc.sql("DELETE FROM outbox_events").update();
        jdbc.sql("DELETE FROM payment_gateway_events").update();
    }

    @Test
    @DisplayName("AC-1: creates payment via gateway, pays invoice, writes outbox and audit")
    void createsPaymentAndMarksInvoicePaidWithOutboxAndAudit() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);

        Reply reply = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(201, reply.status());
        JsonNode body = reply.json();
        String paymentId = body.get("id").asString();
        assertEquals(sample.invoiceId(), body.get("invoiceId").asString());
        assertEquals(sample.accountId(), body.get("accountId").asString());
        assertEquals("120.50", body.get("amount").asString());
        assertEquals("0.00", body.get("refundedAmount").asString());
        assertEquals("SUCCEEDED", body.get("status").asString());
        assertEquals("ch_1", body.get("chargeId").asString());
        assertTrue(body.get("failureReason").isNull());
        assertEquals(1, body.get("attempts").asInt());
        assertEquals("2027-03-10T12:00:00Z", body.get("createdAt").asString());
        assertEquals("2027-03-10T12:00:00Z", body.get("updatedAt").asString());
        assertFalse(body.get("replayed").asBoolean());

        List<RecordedRequest> calls = STUB.requests("POST", "/v1/charges");
        assertEquals(1, calls.size());
        assertEquals("application/json", calls.get(0).contentType());
        assertEquals(paymentId, calls.get(0).idempotencyKey());
        JsonNode gwBody = JSON.readTree(calls.get(0).body());
        assertEquals(paymentId, gwBody.get("merchantReference").asString());
        assertEquals("120.50", gwBody.get("amount").asString());
        assertEquals("USD", gwBody.get("currency").asString());
        assertEquals("Invoice " + sample.invoiceId(), gwBody.get("description").asString());

        Reply inv = get(port, "/api/invoices/" + sample.invoiceId());
        assertEquals("PAID", inv.json().get("status").asString());
        assertEquals("2027-03-10T12:00:00Z", inv.json().get("paidAt").asString());

        List<Map<String, Object>> outboxRows = jdbc.sql("SELECT * FROM outbox_events WHERE aggregate_id = :id")
                .param("id", sample.invoiceId()).query().listOfRows();
        assertEquals(1, outboxRows.size());
        assertEquals("INVOICE", outboxRows.get(0).get("aggregate_type"));
        assertEquals("INVOICE_PAID", outboxRows.get(0).get("event_type"));
        JsonNode outboxPayload = JSON.readTree((String) outboxRows.get(0).get("payload"));
        assertEquals(sample.invoiceId(), outboxPayload.get("invoiceId").asString());
        assertEquals(sample.accountId(), outboxPayload.get("accountId").asString());
        assertEquals(sample.subscriptionId(), outboxPayload.get("subscriptionId").asString());
        assertEquals(paymentId, outboxPayload.get("paymentId").asString());
        assertEquals("120.50", outboxPayload.get("amount").asString());
        assertEquals("2027-03-10T12:00:00Z", outboxPayload.get("paidAt").asString());

        Reply payAudit = get(port, "/api/audit-events?entityType=PAYMENT&entityId=" + paymentId);
        assertEquals(1, payAudit.json().size());
        assertEquals("PAYMENT_SUCCEEDED", payAudit.json().get(0).get("eventType").asString());
        Reply invAudit = get(port, "/api/audit-events?entityType=INVOICE&entityId=" + sample.invoiceId());
        assertEquals("INVOICE_PAID", invAudit.json().get(invAudit.json().size() - 1).get("eventType").asString());
    }

    @Test
    @DisplayName("AC-3: gateway 201 PENDING returns 202 and keeps invoice OPEN without outbox or audit")
    void returns202WhenGatewayRespondsPending() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(201, "{\"chargeId\":\"ch_2\",\"status\":\"PENDING\",\"declineCode\":null}"));

        Reply reply = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(202, reply.status());
        assertEquals("PENDING", reply.json().get("status").asString());
        assertEquals("ch_2", reply.json().get("chargeId").asString());
        assertEquals(1, reply.json().get("attempts").asInt());
        assertTrue(reply.json().get("failureReason").isNull());
        assertEquals("OPEN", get(port, "/api/invoices/" + sample.invoiceId()).json().get("status").asString());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM outbox_events").query(Long.class).single());
        assertEquals(0, get(port, "/api/audit-events?entityType=PAYMENT&entityId=" + reply.json().get("id").asString()).json().size());
    }

    @Test
    @DisplayName("AC-4: gateway 201 DECLINED marks payment FAILED and allows new payment attempt")
    void marksDeclinedPaymentFailedAndAllowsRetryWithNewKey() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        STUB.enqueueChargePost(
                StubResponse.json(201, "{\"chargeId\":\"ch_3\",\"status\":\"DECLINED\",\"declineCode\":\"insufficient_funds\"}"),
                StubResponse.json(201, "{\"chargeId\":\"ch_4\",\"status\":\"SUCCEEDED\",\"declineCode\":null}")
        );

        Reply first = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(201, first.status());
        assertEquals("FAILED", first.json().get("status").asString());
        assertEquals("DECLINED:insufficient_funds", first.json().get("failureReason").asString());
        assertEquals("ch_3", first.json().get("chargeId").asString());
        assertEquals("OPEN", get(port, "/api/invoices/" + sample.invoiceId()).json().get("status").asString());
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM outbox_events WHERE event_type = 'PAYMENT_FAILED'").query(Long.class).single());

        Reply second = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-2\"}");
        assertEquals(201, second.status());
        assertEquals("SUCCEEDED", second.json().get("status").asString());
        assertEquals("PAID", get(port, "/api/invoices/" + sample.invoiceId()).json().get("status").asString());
    }

    @Test
    @DisplayName("AC-5: gateway 422 rejection fails immediately without retries")
    void failsWithoutRetriesOn422Rejection() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(422, "{\"error\":\"invalid\"}"));

        Reply reply = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-422\"}");
        assertEquals(201, reply.status());
        assertEquals("FAILED", reply.json().get("status").asString());
        assertEquals("GATEWAY_REJECTED:422", reply.json().get("failureReason").asString());
        assertEquals(1, reply.json().get("attempts").asInt());
        assertEquals(1, STUB.requests("POST", "/v1/charges").size());
        assertEquals("OPEN", get(port, "/api/invoices/" + sample.invoiceId()).json().get("status").asString());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-6: retries 503 and 429 with identical Idempotency-Key and body until 201 SUCCEEDED")
    void retriesTemporaryGatewayErrorsWithSameIdempotencyKey() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        STUB.enqueueChargePost(
                StubResponse.json(503, "{}"),
                StubResponse.json(429, "{}"),
                StubResponse.json(201, "{\"chargeId\":\"ch_ok\",\"status\":\"SUCCEEDED\",\"declineCode\":null}")
        );

        Reply reply = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-retry\"}");
        assertEquals(201, reply.status());
        assertEquals("SUCCEEDED", reply.json().get("status").asString());
        assertEquals(3, reply.json().get("attempts").asInt());
        List<RecordedRequest> calls = STUB.requests("POST", "/v1/charges");
        assertEquals(3, calls.size());
        assertEquals(calls.get(0).idempotencyKey(), calls.get(1).idempotencyKey());
        assertEquals(calls.get(0).idempotencyKey(), calls.get(2).idempotencyKey());
        assertEquals(calls.get(0).body(), calls.get(2).body());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-7: leaves payment PENDING after 3 consecutive 503 responses")
    void leavesPaymentPendingAfterExhausted503Retries() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        STUB.setDefaultChargePost(StubResponse.json(503, "{}"));

        Reply reply = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-503\"}");
        assertEquals(202, reply.status());
        assertEquals("PENDING", reply.json().get("status").asString());
        assertTrue(reply.json().get("chargeId").isNull());
        assertTrue(reply.json().get("failureReason").isNull());
        assertEquals(3, reply.json().get("attempts").asInt());
        assertEquals(3, STUB.requests("POST", "/v1/charges").size());
        assertEquals("OPEN", get(port, "/api/invoices/" + sample.invoiceId()).json().get("status").asString());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM outbox_events").query(Long.class).single());
    }

    @Test
    @DisplayName("AC-9: persists PENDING payment before calling gateway outside DB transaction")
    void persistsPendingPaymentBeforeCallingGateway() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        STUB.setCustomHandler(req -> {
            if ("POST".equals(req.method()) && "/v1/charges".equals(req.path())) {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                return StubResponse.json(201, "{\"chargeId\":\"ch_held\",\"status\":\"SUCCEEDED\",\"declineCode\":null}");
            }
            return null;
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Reply> firstCall = pool.submit(() ->
                    postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            Reply list = get(port, "/api/invoices/" + sample.invoiceId() + "/payments");
            assertEquals(200, list.status());
            assertEquals(1, list.json().size());
            String paymentId = list.json().get(0).get("id").asString();
            assertEquals("PENDING", list.json().get(0).get("status").asString());
            assertEquals(0, list.json().get(0).get("attempts").asInt());
            assertTrue(list.json().get(0).get("chargeId").isNull());

            Reply manualPay = postJson(port, "/api/invoices/" + sample.invoiceId() + "/pay", "");
            assertEquals(409, manualPay.status());
            assertEquals("PAYMENT_IN_PROGRESS", manualPay.json().get("error").asString());
            assertEquals(paymentId, manualPay.json().get("detail").asString());

            Reply secondKey = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-2\"}");
            assertEquals(409, secondKey.status());
            assertEquals("PAYMENT_IN_PROGRESS", secondKey.json().get("error").asString());

            Reply replay = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
            assertEquals(200, replay.status());
            assertEquals("PENDING", replay.json().get("status").asString());
            assertTrue(replay.json().get("replayed").asBoolean());
            assertEquals(1, STUB.requests("POST", "/v1/charges").size());

            release.countDown();
            Reply finished = firstCall.get(5, TimeUnit.SECONDS);
            assertEquals(201, finished.status());
            assertEquals("SUCCEEDED", finished.json().get("status").asString());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-10: replays payment idempotently with trimmed key without extra gateway call")
    void replaysPaymentWithTrimmedKey() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        Reply first = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(201, first.status());
        String payId = first.json().get("id").asString();

        Reply replay = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\" pay-1 \"}");
        assertEquals(200, replay.status());
        assertEquals(payId, replay.json().get("id").asString());
        assertEquals("SUCCEEDED", replay.json().get("status").asString());
        assertTrue(replay.json().get("replayed").asBoolean());
        assertEquals(1, STUB.requests("POST", "/v1/charges").size());
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM outbox_events WHERE event_type = 'INVOICE_PAID'").query(Long.class).single());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-state")
    @DisplayName("AC-11: returns structured 400, 404, 422, and 409 errors on payment creation")
    void returnsStructuredErrorsOnPaymentCreation() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);

        Reply badJson = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{broken");
        assertEquals(400, badJson.status());
        assertEquals("body", badJson.json().get("detail").asString());

        Reply badPath = postJson(port, "/api/invoices/bad%20id/payments", "{}");
        assertEquals(400, badPath.status());
        assertEquals("invoiceId", badPath.json().get("detail").asString());

        Reply missingKey = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{}");
        assertEquals(400, missingKey.status());
        assertEquals("idempotencyKey", missingKey.json().get("detail").asString());

        Reply unknownInv = postJson(port, "/api/invoices/missing-inv/payments", "{\"idempotencyKey\":\"k1\"}");
        assertEquals(404, unknownInv.status());
        assertEquals("missing-inv", unknownInv.json().get("detail").asString());

        postJson(port, "/api/invoices/" + sample.invoiceId() + "/void", "");
        Reply voided = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"k1\"}");
        assertEquals(422, voided.status());
        assertEquals("INVOICE_NOT_OPEN", voided.json().get("error").asString());
        assertEquals("VOID", voided.json().get("detail").asString());

        SampleInvoice s2 = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(201, "{\"chargeId\":\"ch_p\",\"status\":\"PENDING\",\"declineCode\":null}"));
        Reply p1 = postJson(port, "/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"k1\"}");
        Reply inProg = postJson(port, "/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"k2\"}");
        assertEquals(409, inProg.status());
        assertEquals("PAYMENT_IN_PROGRESS", inProg.json().get("error").asString());
        assertEquals(p1.json().get("id").asString(), inProg.json().get("detail").asString());
    }

    @Test
    @Tag("risk-order")
    @DisplayName("AC-12: reads payment by id and lists invoice payments in creation seq order")
    void readsPaymentAndListsInvoicePaymentsInCreationOrder() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        assertEquals(0, get(port, "/api/invoices/" + sample.invoiceId() + "/payments").json().size());

        STUB.enqueueChargePost(
                StubResponse.json(201, "{\"chargeId\":\"ch_1\",\"status\":\"DECLINED\",\"declineCode\":\"err\"}"),
                StubResponse.json(201, "{\"chargeId\":\"ch_2\",\"status\":\"SUCCEEDED\",\"declineCode\":null}")
        );
        Reply p1 = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        Reply p2 = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-2\"}");

        Reply single = get(port, "/api/payments/" + p2.json().get("id").asString());
        assertEquals(200, single.status());
        assertEquals("SUCCEEDED", single.json().get("status").asString());
        assertFalse(single.json().get("replayed").asBoolean());

        Reply list = get(port, "/api/invoices/" + sample.invoiceId() + "/payments");
        assertEquals(200, list.status());
        assertEquals(2, list.json().size());
        assertEquals(p1.json().get("id").asString(), list.json().get(0).get("id").asString());
        assertEquals(p2.json().get("id").asString(), list.json().get(1).get("id").asString());
        assertFalse(list.json().get(0).get("replayed").asBoolean());
        assertFalse(list.json().get(1).get("replayed").asBoolean());

        Reply nfPay = get(port, "/api/payments/unknown-pay");
        assertEquals(404, nfPay.status());
        assertEquals("unknown-pay", nfPay.json().get("detail").asString());

        Reply nfInv = get(port, "/api/invoices/unknown-inv/payments");
        assertEquals(404, nfInv.status());
        assertEquals("unknown-inv", nfInv.json().get("detail").asString());

        Reply badPay = get(port, "/api/payments/bad%20id");
        assertEquals(400, badPay.status());
        assertEquals("paymentId", badPay.json().get("detail").asString());

        Reply badInv = get(port, "/api/invoices/bad%20id/payments");
        assertEquals(400, badInv.status());
        assertEquals("invoiceId", badInv.json().get("detail").asString());
    }

    @Test
    @Tag("risk-state")
    @Tag("risk-contract")
    @DisplayName("AC-13: guards manual pay and void on PENDING payment and allows otherwise")
    void guardsManualPayAndVoidOnPendingPayment() throws Exception {
        SampleInvoice sPending = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(201, "{\"chargeId\":\"ch_p\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String pendingId = postJson(port, "/api/invoices/" + sPending.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();

        Reply payBlocked = postJson(port, "/api/invoices/" + sPending.invoiceId() + "/pay", "");
        assertEquals(409, payBlocked.status());
        assertEquals("PAYMENT_IN_PROGRESS", payBlocked.json().get("error").asString());
        assertEquals(pendingId, payBlocked.json().get("detail").asString());

        Reply voidBlocked = postJson(port, "/api/invoices/" + sPending.invoiceId() + "/void", "");
        assertEquals(409, voidBlocked.status());
        assertEquals("PAYMENT_IN_PROGRESS", voidBlocked.json().get("error").asString());

        SampleInvoice sFailed = createSampleInvoice(port);
        STUB.enqueueChargePost(StubResponse.json(201, "{\"chargeId\":\"ch_f\",\"status\":\"DECLINED\",\"declineCode\":\"x\"}"));
        postJson(port, "/api/invoices/" + sFailed.invoiceId() + "/payments", "{\"idempotencyKey\":\"pf\"}");
        Reply manualPaid = postJson(port, "/api/invoices/" + sFailed.invoiceId() + "/pay", "");
        assertEquals(200, manualPaid.status());
        assertEquals("PAID", manualPaid.json().get("status").asString());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM outbox_events WHERE event_type = 'INVOICE_PAID'").query(Long.class).single());
        assertEquals(422, postJson(port, "/api/invoices/" + sFailed.invoiceId() + "/pay", "").status());
    }

    @Test
    @Tag("risk-contract")
    @DisplayName("AC-34: legacy endpoints without payments keep paths, fields, and error codes unchanged")
    void preservesLegacyEndpointsWithoutPayments() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        Reply inv = get(port, "/api/invoices/" + sample.invoiceId());
        assertEquals(200, inv.status());
        assertEquals("OPEN", inv.json().get("status").asString());
        assertEquals("120.50", inv.json().get("total").asString());

        Reply voided = postJson(port, "/api/invoices/" + sample.invoiceId() + "/void", "");
        assertEquals(200, voided.status());
        assertEquals("VOID", voided.json().get("status").asString());
        Reply payVoided = postJson(port, "/api/invoices/" + sample.invoiceId() + "/pay", "");
        assertEquals(422, payVoided.status());
        assertEquals("INVOICE_NOT_OPEN", payVoided.json().get("error").asString());
        assertEquals("VOID", payVoided.json().get("detail").asString());
    }

    @Test
    @DisplayName("AC-35: never invokes PaymentGateway inside an active database transaction")
    void callsGatewayOutsideTransactionForPaymentsRefundsAndReconciliation() throws Exception {
        SampleInvoice s1 = createSampleInvoice(port);
        String payId = postJson(port, "/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"p1\"}")
                .json().get("id").asString();
        assertEquals(201, postJson(port, "/api/payments/" + payId + "/refunds",
                "{\"idempotencyKey\":\"r1\",\"amount\":\"10.00\"}").status());

        SampleInvoice s2 = createSampleInvoice(port);
        STUB.setDefaultChargePost(StubResponse.json(503, "{}"));
        assertEquals(202, postJson(port, "/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"p2\"}").status());
        STUB.setDefaultRefundPost(StubResponse.json(503, "{}"));
        assertEquals(202, postJson(port, "/api/payments/" + payId + "/refunds",
                "{\"idempotencyKey\":\"r2\",\"amount\":\"10.00\"}").status());

        clock.setInstant(MutableTestClock.T0.plusSeconds(15 * 60));
        assertEquals(200, postJson(port, "/api/payments/reconcile", "").status());

        assertTrue(txMonitor.createChargeCalls.get() > 0);
        assertTrue(txMonitor.createRefundCalls.get() > 0);
        assertTrue(txMonitor.getChargeCalls.get() > 0);
        assertTrue(txMonitor.getRefundCalls.get() > 0);
        assertEquals(0, txMonitor.txViolations.get());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-42: returns 409 CONCURRENT_MODIFICATION on H2 row lock timeout without calling gateway")
    void returns409OnDatabaseLockTimeoutWithoutCallingGateway() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM invoices WHERE id = ? FOR UPDATE")) {
                ps.setString(1, sample.invoiceId());
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                }
                Reply locked = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p-lock\"}");
                assertEquals(409, locked.status());
                assertEquals("CONCURRENT_MODIFICATION", locked.json().get("error").asString());
                assertEquals("transaction", locked.json().get("detail").asString());
            } finally {
                conn.rollback();
            }
        }
        assertEquals(0, STUB.requests("POST", "/v1/charges").size());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM payments WHERE invoice_id = :id")
                .param("id", sample.invoiceId()).query(Long.class).single());
    }
}
