package com.example.billing.adapter.web;

import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.DEFAULT_SECRET;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.T0_UNIX;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.createSampleInvoice;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.get;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.postJson;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.postWebhook;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.sign;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.example.billing.adapter.web.PaymentIntegrationTestSupport.Reply;
import com.example.billing.adapter.web.PaymentIntegrationTestSupport.SampleInvoice;
import com.example.billing.adapter.web.StubGatewayServer.StubResponse;
import com.example.billing.application.AuditEventRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@Tag("no-mutate")
@Tag("risk-atomicity")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "billing.gateway.initial-backoff=PT0.02S",
                "billing.payments.reconcile-interval=PT1H"
        }
)
@Import(PaymentIntegrationTestConfig.class)
class PaymentRollbackIntegrationTest {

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

    @MockitoSpyBean
    private AuditEventRepository auditEventRepository;

    @BeforeEach
    void resetState() {
        reset(auditEventRepository);
        STUB.reset();
        clock.reset();
        jdbc.sql("DELETE FROM refunds").update();
        jdbc.sql("DELETE FROM payments").update();
        jdbc.sql("DELETE FROM outbox_events").update();
        jdbc.sql("DELETE FROM payment_gateway_events").update();
    }

    @Test
    @DisplayName("AC-36: audit failure rolls back payment outcome, webhook, reconcile, and refund atomically")
    void rollsBackEntireOutcomeTransactionOnAuditFailure() throws Exception {
        // 1) Direct gateway charge outcome rollback -> payment remains PENDING, invoice OPEN, 0 outbox/audit; reconcile closes it
        SampleInvoice s1 = createSampleInvoice(port);
        doThrow(new RuntimeException("audit boom"))
                .when(auditEventRepository).append(argThat(e -> e != null && "INVOICE_PAID".equals(e.eventType())));
        Reply directFail = postJson(port, "/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"p-rb\"}");
        assertEquals(500, directFail.status());
        String p1 = get(port, "/api/invoices/" + s1.invoiceId() + "/payments").json().get(0).get("id").asString();
        assertEquals("PENDING", get(port, "/api/payments/" + p1).json().get("status").asString());
        assertEquals("OPEN", get(port, "/api/invoices/" + s1.invoiceId()).json().get("status").asString());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM outbox_events").query(Long.class).single());
        assertEquals(0, get(port, "/api/audit-events?entityType=PAYMENT&entityId=" + p1).json().size());

        // 2) Webhook rollback -> event not saved, retry after clearing failure returns APPLIED
        byte[] whBody = ("{\"eventId\":\"evt_rb\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_wh\","
                + "\"merchantReference\":\"" + p1 + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        String whSig = sign(T0_UNIX, whBody, DEFAULT_SECRET);
        assertEquals(500, postWebhook(port, whSig, whBody, "application/json").status());
        assertEquals("PENDING", get(port, "/api/payments/" + p1).json().get("status").asString());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM payment_gateway_events WHERE event_id = 'evt_rb'").query(Long.class).single());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM outbox_events").query(Long.class).single());

        // 3) Reconcile rollback -> stays PENDING; then clearing failure lets webhook succeed
        clock.setInstant(Instant.parse("2027-03-10T12:15:00Z"));
        STUB.setDefaultChargeGet(StubResponse.json(200, "{\"chargeId\":\"ch_rec\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
        assertEquals(500, postJson(port, "/api/payments/reconcile", "").status());
        assertEquals("PENDING", get(port, "/api/payments/" + p1).json().get("status").asString());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM outbox_events").query(Long.class).single());

        reset(auditEventRepository);
        clock.reset();
        Reply retryWh = postWebhook(port, whSig, whBody, "application/json");
        assertEquals(200, retryWh.status());
        assertEquals("APPLIED", retryWh.json().get("outcome").asString());
        assertEquals("PAID", get(port, "/api/invoices/" + s1.invoiceId()).json().get("status").asString());

        // 4) Refund outcome rollback -> refund stays PENDING, refundedAmount stays 0.00; reconcile closes it
        doThrow(new RuntimeException("refund audit boom"))
                .when(auditEventRepository).append(argThat(e -> e != null && "PAYMENT_REFUNDED".equals(e.eventType())));
        assertEquals(500, postJson(port, "/api/payments/" + p1 + "/refunds",
                "{\"idempotencyKey\":\"r-rb\",\"amount\":\"30.00\"}").status());
        assertEquals("PENDING", get(port, "/api/payments/" + p1 + "/refunds").json().get(0).get("status").asString());
        assertEquals("0.00", get(port, "/api/payments/" + p1).json().get("refundedAmount").asString());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM outbox_events WHERE event_type = 'PAYMENT_REFUNDED'").query(Long.class).single());

        reset(auditEventRepository);
        clock.setInstant(Instant.parse("2027-03-10T12:15:00Z"));
        STUB.enqueueRefundGet(StubResponse.json(200, "{\"refundId\":\"re_rec\",\"status\":\"SUCCEEDED\"}"));
        Reply rec = postJson(port, "/api/payments/reconcile", "");
        assertEquals(200, rec.status());
        assertEquals(1, rec.json().get("succeeded").asInt());
        assertEquals("30.00", get(port, "/api/payments/" + p1).json().get("refundedAmount").asString());
        assertEquals("PARTIALLY_REFUNDED", get(port, "/api/payments/" + p1).json().get("status").asString());
    }
}
