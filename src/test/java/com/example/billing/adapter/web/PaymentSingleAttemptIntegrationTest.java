package com.example.billing.adapter.web;

import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.createSampleInvoice;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.postJson;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.billing.adapter.web.PaymentIntegrationTestSupport.Reply;
import com.example.billing.adapter.web.PaymentIntegrationTestSupport.SampleInvoice;
import com.example.billing.adapter.web.StubGatewayServer.StubResponse;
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
                "billing.gateway.max-attempts=1",
                "billing.gateway.initial-backoff=PT0.01S",
                "billing.payments.reconcile-interval=PT1H"
        }
)
@Import(PaymentIntegrationTestConfig.class)
class PaymentSingleAttemptIntegrationTest {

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
    @DisplayName("AC-33: max-attempts=1 performs exactly one gateway call on temporary error")
    void respectsMaxAttemptsEqualsOnePropertyOverride() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        STUB.setDefaultChargePost(StubResponse.json(503, "{}"));

        Reply reply = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p-1\"}");
        assertEquals(202, reply.status());
        assertEquals("PENDING", reply.json().get("status").asString());
        assertEquals(1, reply.json().get("attempts").asInt());
        assertEquals(1, STUB.requests("POST", "/v1/charges").size());
    }
}
