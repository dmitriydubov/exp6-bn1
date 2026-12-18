package com.example.billing.adapter.web;

import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.DEFAULT_SECRET;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.createSampleInvoice;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.postJson;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.postWebhook;
import static com.example.billing.adapter.web.PaymentIntegrationTestSupport.sign;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.gateway.HttpPaymentGateway;
import com.example.billing.adapter.web.PaymentIntegrationTestSupport.Reply;
import com.example.billing.adapter.web.PaymentIntegrationTestSupport.SampleInvoice;
import com.example.billing.adapter.web.StubGatewayServer.StubResponse;
import com.example.billing.application.CreatePaymentCommand;
import com.example.billing.application.PaymentService;
import com.example.billing.application.PaymentWriteResult;
import com.example.billing.application.RetrySettings;
import com.example.billing.domain.PaymentStatus;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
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
                "billing.gateway.read-timeout=PT0.3S",
                "billing.gateway.initial-backoff=PT0.02S",
                "billing.gateway.signature-tolerance=PT1M",
                "billing.payments.reconcile-interval=PT1H"
        }
)
@Import(PaymentIntegrationTestConfig.class)
class PaymentPropertiesAndTimeoutsIntegrationTest {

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
    private com.example.billing.application.PaymentTransactionService paymentTx;

    @Autowired
    private com.example.billing.application.PaymentRepository paymentRepository;

    @Autowired
    private com.example.billing.application.InvoiceRepository invoiceRepository;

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
    @Tag("risk-infra-errors")
    @DisplayName("AC-6: retries read-timeout after configured PT0.3S and succeeds on second call")
    void retriesReadTimeoutAndSucceedsOnSecondCall() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        STUB.enqueueChargePost(
                StubResponse.delayed(201, "{\"chargeId\":\"ch_slow\",\"status\":\"SUCCEEDED\",\"declineCode\":null}", 1000L),
                StubResponse.json(201, "{\"chargeId\":\"ch_fast\",\"status\":\"SUCCEEDED\",\"declineCode\":null}")
        );

        long start = System.nanoTime();
        Reply reply = postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p-to\"}");
        long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();

        assertEquals(201, reply.status());
        assertEquals("SUCCEEDED", reply.json().get("status").asString());
        assertEquals("ch_fast", reply.json().get("chargeId").asString());
        assertEquals(2, reply.json().get("attempts").asInt());
        assertEquals(2, STUB.requests("POST", "/v1/charges").size());
        assertTrue(elapsedMs >= 200 && elapsedMs < 950, "Expected timeout retry around 300ms, got " + elapsedMs + "ms");
    }

    @Test
    @DisplayName("AC-22: reconcile-interval PT1H delays first scheduled run so no background GET occurs")
    void delaysFirstScheduledReconcileByInterval() throws Exception {
        SampleInvoice sample = createSampleInvoice(port);
        STUB.setDefaultChargePost(StubResponse.json(503, "{}"));
        postJson(port, "/api/invoices/" + sample.invoiceId() + "/payments", "{\"idempotencyKey\":\"p-1h\"}");
        clock.setInstant(MutableTestClock.T0.plusSeconds(3600));
        Thread.sleep(300L);
        assertEquals(0, STUB.requests("GET", "/v1/charges").size());
    }

    @Test
    @DisplayName("AC-33: application.properties defines all defaults and Spring overrides signature-tolerance")
    void checksDefaultPropertiesAndSignatureToleranceOverride() throws Exception {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of("src/main/resources/application.properties"))) {
            props.load(in);
        }
        assertEquals("never", props.getProperty("spring.sql.init.mode"));
        assertEquals("http://localhost:8099", props.getProperty("billing.gateway.base-url"));
        assertEquals("PT1S", props.getProperty("billing.gateway.connect-timeout"));
        assertEquals("PT2S", props.getProperty("billing.gateway.read-timeout"));
        assertEquals("3", props.getProperty("billing.gateway.max-attempts"));
        assertEquals("PT0.2S", props.getProperty("billing.gateway.initial-backoff"));
        assertEquals("USD", props.getProperty("billing.gateway.currency"));
        assertEquals("${BILLING_GATEWAY_WEBHOOK_SECRET:local-dev-secret}", props.getProperty("billing.gateway.webhook-secret"));
        assertEquals("PT5M", props.getProperty("billing.gateway.signature-tolerance"));
        assertEquals("PT15M", props.getProperty("billing.payments.stuck-after"));
        assertEquals("PT1M", props.getProperty("billing.payments.reconcile-interval"));
        assertEquals("PT1S", props.getProperty("billing.outbox.publish-interval"));

        byte[] body = ("{\"eventId\":\"e_tol\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_1\","
                + "\"merchantReference\":\"p-none\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        String stale61 = String.valueOf(MutableTestClock.T0.minusSeconds(61).getEpochSecond());
        Reply stale = postWebhook(port, sign(stale61, body, DEFAULT_SECRET), body, "application/json");
        assertEquals(401, stale.status());
        assertEquals("STALE_SIGNATURE", stale.json().get("error").asString());
        assertEquals("t", stale.json().get("detail").asString());

        String valid60 = String.valueOf(MutableTestClock.T0.minusSeconds(60).getEpochSecond());
        Reply ok = postWebhook(port, sign(valid60, body, DEFAULT_SECRET), body, "application/json");
        assertEquals(200, ok.status());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-7: closed gateway port exhausts 3 connection attempts and keeps payment PENDING")
    void handlesClosedGatewayPortByKeepingPaymentPending() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        HttpPaymentGateway closedGw = new HttpPaymentGateway(
                "http://127.0.0.1:" + closedPort,
                Duration.ofMillis(300),
                Duration.ofMillis(300),
                "USD",
                PaymentIntegrationTestSupport.JSON
        );
        PaymentService closedService = new PaymentService(
                paymentTx,
                paymentRepository,
                invoiceRepository,
                closedGw,
                d -> { },
                new RetrySettings(3, Duration.ofMillis(10))
        );
        SampleInvoice sample = createSampleInvoice(port);
        PaymentWriteResult res = closedService.createPayment(new CreatePaymentCommand(sample.invoiceId(), "p-closed"));
        assertEquals(PaymentStatus.PENDING, res.payment().status());
        assertEquals(3, res.payment().attempts());
        assertTrue(res.payment().chargeId() == null);
    }
}
