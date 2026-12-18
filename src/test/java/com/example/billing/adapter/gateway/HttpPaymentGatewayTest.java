package com.example.billing.adapter.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.example.billing.application.PaymentGateway;
import com.example.billing.domain.Money;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class HttpPaymentGatewayTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger responseStatus = new AtomicInteger(201);
    private final AtomicReference<String> responseBody = new AtomicReference<>(
            "{\"chargeId\":\"ch_1\",\"status\":\"SUCCEEDED\",\"declineCode\":null}");
    private final AtomicInteger delayMillis = new AtomicInteger(0);
    private final AtomicReference<String> capturedBody = new AtomicReference<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            capturedBody.set(new String(reqBytes, StandardCharsets.UTF_8));
            int delay = delayMillis.get();
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] out = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus.get(), out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("AC-2: sends configured billing.gateway.currency in charge request body")
    void sendsConfiguredCurrencyInChargeBody() throws Exception {
        HttpPaymentGateway gw = new HttpPaymentGateway(
                baseUrl, Duration.ofSeconds(1), Duration.ofSeconds(2), "EUR", JSON);

        PaymentGateway.ChargeResult res = gw.createCharge(
                new PaymentGateway.ChargeRequest("pay-1", Money.parse("120.50"), "inv-1"));

        assertEquals(new PaymentGateway.ChargeResult.Succeeded("ch_1"), res);
        JsonNode sent = JSON.readTree(capturedBody.get());
        assertEquals("EUR", sent.get("currency").asString());
        assertEquals("pay-1", sent.get("merchantReference").asString());
        assertEquals("120.50", sent.get("amount").asString());
        assertEquals("Invoice inv-1", sent.get("description").asString());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-infra-errors")
    @DisplayName("AC-38: classifies all gateway HTTP responses, malformed bodies, field bounds, timeouts, and connection errors")
    void classifiesAllGatewayResponsesAndErrors() throws Exception {
        HttpPaymentGateway gw = new HttpPaymentGateway(
                baseUrl, Duration.ofMillis(300), Duration.ofMillis(250), "USD", JSON);
        PaymentGateway.ChargeRequest chargeReq = new PaymentGateway.ChargeRequest("p1", Money.parse("10.00"), "i1");
        PaymentGateway.RefundRequest refundReq = new PaymentGateway.RefundRequest("r1", "ch_1", Money.parse("5.00"));

        setResponse(201, "{\"chargeId\":\"ch_s\",\"status\":\"SUCCEEDED\",\"declineCode\":null}");
        assertEquals(new PaymentGateway.ChargeResult.Succeeded("ch_s"), gw.createCharge(chargeReq));
        setResponse(201, "{\"chargeId\":\"ch_p\",\"status\":\"PENDING\",\"declineCode\":null}");
        assertEquals(new PaymentGateway.ChargeResult.Pending("ch_p"), gw.createCharge(chargeReq));
        setResponse(201, "{\"chargeId\":\"ch_d\",\"status\":\"DECLINED\",\"declineCode\":\"expired\"}");
        assertEquals(new PaymentGateway.ChargeResult.Declined("ch_d", "expired"), gw.createCharge(chargeReq));

        for (int code : new int[]{400, 409, 422}) {
            setResponse(code, "{\"error\":\"bad\"}");
            assertEquals(new PaymentGateway.ChargeResult.Rejected(code), gw.createCharge(chargeReq));
            assertEquals(new PaymentGateway.RefundResult.Rejected(code), gw.createRefund(refundReq));
        }

        for (int code : new int[]{429, 500, 502, 503, 504, 200, 202, 301, 401, 403, 404}) {
            setResponse(code, "{\"chargeId\":\"ch_1\",\"status\":\"SUCCEEDED\"}");
            assertInstanceOf(PaymentGateway.ChargeResult.TemporaryError.class, gw.createCharge(chargeReq));
            setResponse(code, "{\"refundId\":\"re_1\",\"status\":\"SUCCEEDED\"}");
            assertInstanceOf(PaymentGateway.RefundResult.TemporaryError.class, gw.createRefund(refundReq));
        }

        for (String badBody : new String[]{
                "not-json",
                "[]",
                "{\"chargeId\":\"ch_1\",\"status\":\"UNKNOWN\"}",
                "{\"chargeId\":\"\",\"status\":\"SUCCEEDED\"}",
                "{\"chargeId\":\"" + "c".repeat(201) + "\",\"status\":\"SUCCEEDED\"}",
                "{\"chargeId\":\"ch_1\",\"status\":\"DECLINED\",\"declineCode\":\"" + "d".repeat(201) + "\"}"
        }) {
            setResponse(201, badBody);
            assertInstanceOf(PaymentGateway.ChargeResult.TemporaryError.class, gw.createCharge(chargeReq));
        }

        setResponse(201, "{\"refundId\":\"re_1\",\"status\":\"SUCCEEDED\"}");
        assertEquals(new PaymentGateway.RefundResult.Succeeded("re_1"), gw.createRefund(refundReq));
        setResponse(201, "{\"refundId\":\"re_2\",\"status\":\"FAILED\"}");
        assertEquals(new PaymentGateway.RefundResult.Failed("re_2"), gw.createRefund(refundReq));
        setResponse(201, "{\"refundId\":\"" + "r".repeat(201) + "\",\"status\":\"SUCCEEDED\"}");
        assertInstanceOf(PaymentGateway.RefundResult.TemporaryError.class, gw.createRefund(refundReq));

        setResponse(200, "{\"chargeId\":\"ch_q\",\"status\":\"SUCCEEDED\",\"declineCode\":null}");
        assertEquals(new PaymentGateway.ChargeLookupResult.Succeeded("ch_q"), gw.getChargeByMerchantReference("p1"));
        setResponse(404, "{}");
        assertEquals(new PaymentGateway.ChargeLookupResult.NotFound(), gw.getChargeByMerchantReference("p1"));
        setResponse(503, "{}");
        assertInstanceOf(PaymentGateway.ChargeLookupResult.TemporaryError.class, gw.getChargeByMerchantReference("p1"));

        setResponse(200, "{\"refundId\":\"re_q\",\"status\":\"FAILED\"}");
        assertEquals(new PaymentGateway.RefundLookupResult.Failed("re_q"), gw.getRefundByMerchantReference("r1"));
        setResponse(404, "{}");
        assertEquals(new PaymentGateway.RefundLookupResult.NotFound(), gw.getRefundByMerchantReference("r1"));
        setResponse(502, "{}");
        assertInstanceOf(PaymentGateway.RefundLookupResult.TemporaryError.class, gw.getRefundByMerchantReference("r1"));

        delayMillis.set(600);
        setResponse(201, "{\"chargeId\":\"ch_t\",\"status\":\"SUCCEEDED\"}");
        assertInstanceOf(PaymentGateway.ChargeResult.TemporaryError.class, gw.createCharge(chargeReq));
        assertInstanceOf(PaymentGateway.ChargeLookupResult.TemporaryError.class, gw.getChargeByMerchantReference("p1"));
        delayMillis.set(0);

        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        HttpPaymentGateway closedGw = new HttpPaymentGateway(
                "http://127.0.0.1:" + closedPort, Duration.ofMillis(300), Duration.ofMillis(300), "USD", JSON);
        assertInstanceOf(PaymentGateway.ChargeResult.TemporaryError.class, closedGw.createCharge(chargeReq));
        assertInstanceOf(PaymentGateway.RefundResult.TemporaryError.class, closedGw.createRefund(refundReq));
    }

    private void setResponse(int status, String body) {
        responseStatus.set(status);
        responseBody.set(body);
    }
}
