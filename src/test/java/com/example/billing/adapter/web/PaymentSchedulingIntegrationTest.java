package com.example.billing.adapter.web;

import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.createSampleInvoice;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.get;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.postJson;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.web.PaymentIntegrationTestSupport.Reply;
import com.example.billing.adapter.web.PaymentIntegrationTestSupport.SampleInvoice;
import com.example.billing.adapter.web.StubGatewayServer.StubResponse;
import java.time.Duration;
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
                "billing.gateway.initial-backoff=PT0.01S",
                "billing.payments.stuck-after=PT1M",
                "billing.payments.reconcile-interval=PT0.2S"
        }
)
@Import(PaymentIntegrationTestConfig.class)
class PaymentSchedulingIntegrationTest {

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
    @DisplayName("AC-22: scheduled reconciliation automatically closes stuck PENDING payment within 5 seconds")
    void scheduledReconcilerClosesStuckPaymentAutomatically() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        STUB.setDefaultChargePost(StubResponse.json(503, "{}"));
        STUB.setDefaultChargeGet(StubResponse.json(200, "{\"chargeId\":\"ch_auto\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));

        Reply created = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p-auto\"}");
        assertEquals(202, created.status());
        String payId = created.json().get("id").asString();

        clock.setInstant(MutableTestClock.T0.plusSeconds(120));

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertEquals("SUCCEEDED", get(port, "/api/payments/" + payId).json().get("status").asString());
            assertEquals("PAID", get(port, "/api/invoices/" + sample.invoiceId()).json().get("status").asString());
        });
        assertTrue(STUB.requests("GET", "/v1/charges").size() >= 1);
    }
}
