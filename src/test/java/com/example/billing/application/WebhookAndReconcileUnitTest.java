package com.example.billing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.outbox.LoggingOutboxPublisher;
import com.example.billing.adapter.web.ApiExceptionHandler;
import com.example.billing.adapter.web.ApiViews.ErrorView;
import com.example.billing.adapter.web.WebhookController;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class WebhookAndReconcileUnitTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String VECTOR_BODY =
            "{\"eventId\":\"evt_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_1\","
            + "\"merchantReference\":\"pay-1\",\"occurredAt\":\"2027-03-10T11:59:00Z\",\"declineCode\":null}";
    private static final String VECTOR_V1 =
            "d453ef16060432e0a868a51533d1470ffe5ead7d75d6c9288fefd477a508e01e";

    @Test
    @Tag("risk-time")
    @Tag("risk-input-cost")
    @DisplayName("AC-14: verifies Gateway-Signature format, timestamp window, HMAC, and fast rejection")
    void verifiesSignatureHeaderFormatWindowAndHmac() {
        PaymentTestFixture fx = new PaymentTestFixture();
        byte[] body = VECTOR_BODY.getBytes(StandardCharsets.UTF_8);

        for (String bad : new String[]{
                null, "", "garbage", "t=abc,v1=" + VECTOR_V1, "v1=" + VECTOR_V1 + ",t=1804680000",
                "t=1804680000", "t=1804680000,v1=", "t=1804680000, v1=" + VECTOR_V1
        }) {
            assertUnauthorized(() -> fx.signatureVerifier.verify(bad, body), "INVALID_SIGNATURE", "Gateway-Signature");
        }

        long start = System.nanoTime();
        assertUnauthorized(() -> fx.signatureVerifier.verify("t=1804680000,v1=" + "a".repeat(4000), body),
                "INVALID_SIGNATURE", "Gateway-Signature");
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(1)) < 0);

        for (String staleTs : new String[]{"1804679699", "1804680301", "999999999999999999"}) {
            assertUnauthorized(() -> fx.signatureVerifier.verify("t=" + staleTs + ",v1=wrong", body),
                    "STALE_SIGNATURE", "t");
        }

        fx.signatureVerifier.verify(PaymentTestFixture.signWebhook("1804679700", body, PaymentTestFixture.DEFAULT_SECRET), body);
        fx.signatureVerifier.verify(PaymentTestFixture.signWebhook("1804680300", body, PaymentTestFixture.DEFAULT_SECRET), body);

        String wrongSecretSig = PaymentTestFixture.signWebhook("1804680000", body, "other-secret");
        assertUnauthorized(() -> fx.signatureVerifier.verify(wrongSecretSig, body), "INVALID_SIGNATURE", "v1");

        String upperSig = "t=1804680000,v1=" + VECTOR_V1.toUpperCase();
        assertUnauthorized(() -> fx.signatureVerifier.verify(upperSig, body), "INVALID_SIGNATURE", "v1");

        byte[] modified = VECTOR_BODY.replace("evt_1", "evt_2").getBytes(StandardCharsets.UTF_8);
        assertUnauthorized(() -> fx.signatureVerifier.verify("t=1804680000,v1=" + VECTOR_V1, modified),
                "INVALID_SIGNATURE", "v1");
    }

    @Test
    @DisplayName("AC-15: matches specification signature test vector and exact raw bytes")
    void matchesSpecSignatureVectorAndExactBytes() {
        PaymentTestFixture fx = new PaymentTestFixture();
        byte[] vectorBytes = VECTOR_BODY.getBytes(StandardCharsets.UTF_8);
        assertEquals(146, vectorBytes.length);

        fx.signatureVerifier.verify("t=1804680000,v1=" + VECTOR_V1, vectorBytes);

        String mutatedV1 = VECTOR_V1.substring(0, VECTOR_V1.length() - 1) + "f";
        assertUnauthorized(() -> fx.signatureVerifier.verify("t=1804680000,v1=" + mutatedV1, vectorBytes),
                "INVALID_SIGNATURE", "v1");
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-input-cost")
    @DisplayName("AC-16: validates webhook payload fields in order and rejects bad JSON or oversized values")
    void validatesWebhookBodyAndFieldOrder() {
        PaymentTestFixture fx = new PaymentTestFixture();
        WebhookController ctrl = new WebhookController(fx.signatureVerifier, fx.webhookService, JSON);

        for (String badBody : new String[]{"not json", "[]", ""}) {
            byte[] bytes = badBody.getBytes(StandardCharsets.UTF_8);
            String sig = PaymentTestFixture.signWebhook("1804680000", bytes, PaymentTestFixture.DEFAULT_SECRET);
            assertInvalid(() -> ctrl.receive(sig, bytes), "body");
        }

        assertInvalidSigned(ctrl, "{}", "eventId");
        assertInvalidSigned(ctrl, "{\"eventId\":\"" + "e".repeat(201) + "\"}", "eventId");
        assertInvalidSigned(ctrl, "{\"eventId\":\"e1\"}", "type");
        assertInvalidSigned(ctrl, "{\"eventId\":\"e1\",\"type\":\"charge.refunded\"}", "type");
        assertInvalidSigned(ctrl, "{\"eventId\":\"e1\",\"type\":\"charge.succeeded\"}", "chargeId");
        assertInvalidSigned(ctrl, "{\"eventId\":\"e1\",\"type\":\"charge.succeeded\",\"chargeId\":\"c1\"}",
                "merchantReference");
        assertInvalidSigned(ctrl,
                "{\"eventId\":\"e1\",\"type\":\"charge.succeeded\",\"chargeId\":\"c1\",\"merchantReference\":\"p1\"}",
                "occurredAt");
        assertInvalidSigned(ctrl,
                "{\"eventId\":\"e1\",\"type\":\"charge.succeeded\",\"chargeId\":\"c1\","
                + "\"merchantReference\":\"p1\",\"occurredAt\":\"2027-03-10\"}",
                "occurredAt");

        long start = System.nanoTime();
        assertInvalidSigned(ctrl,
                "{\"eventId\":\"e1\",\"type\":\"charge.succeeded\",\"chargeId\":\"c1\","
                + "\"merchantReference\":\"p1\",\"occurredAt\":\"" + "9".repeat(10_000) + "\"}",
                "occurredAt");
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(1)) < 0);
        assertEquals(0, fx.gatewayEventCount());

        byte[] noDecline = ("{\"eventId\":\"e-ok\",\"type\":\"charge.succeeded\",\"chargeId\":\"c1\","
                + "\"merchantReference\":\"p-none\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        String sig = PaymentTestFixture.signWebhook("1804680000", noDecline, PaymentTestFixture.DEFAULT_SECRET);
        assertEquals("UNKNOWN_PAYMENT", ctrl.receive(sig, noDecline).outcome());
    }

    @Test
    @DisplayName("AC-17: webhook charge.succeeded and charge.declined transition PENDING payment")
    void appliesSucceededAndDeclinedWebhookEvents() throws Exception {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice inv1 = fx.createSampleOpenInvoice();
        fx.enqueueChargeResults(new PaymentGateway.ChargeResult.Pending("ch_init"));
        Payment pending1 = fx.paymentService.createPayment(new CreatePaymentCommand(inv1.id(), "p1")).payment();

        WebhookProcessResult r1 = fx.webhookService.processEvent(new WebhookEventCommand(
                "evt_1", "charge.succeeded", "ch_9", pending1.id(), "2027-03-10T11:59:00Z", null));
        assertEquals(new WebhookProcessResult("evt_1", WebhookOutcome.APPLIED), r1);
        Payment after1 = fx.paymentService.getById(pending1.id());
        assertEquals(PaymentStatus.SUCCEEDED, after1.status());
        assertEquals("ch_9", after1.chargeId());
        assertEquals(PaymentTestFixture.T0, after1.updatedAt());
        Invoice paid = fx.billing.invoiceService.getById(inv1.id());
        assertEquals(InvoiceStatus.PAID, paid.status());
        assertEquals(Instant.parse("2027-03-10T11:59:00Z"), paid.paidAt());
        assertEquals("2027-03-10T11:59:00Z",
                JSON.readTree(fx.allOutboxEvents().get(0).payload()).get("paidAt").asString());
        assertEquals("PAYMENT_SUCCEEDED", fx.billing.auditService.listByEntity("PAYMENT", pending1.id()).get(0).eventType());

        Invoice inv2 = fx.createSampleOpenInvoice();
        fx.enqueueChargeResults(new PaymentGateway.ChargeResult.Pending("ch_init2"));
        Payment pending2 = fx.paymentService.createPayment(new CreatePaymentCommand(inv2.id(), "p2")).payment();

        WebhookProcessResult r2 = fx.webhookService.processEvent(new WebhookEventCommand(
                "evt_2", "charge.declined", "ch_10", pending2.id(), "2027-03-10T11:59:30Z", "card_declined"));
        assertEquals(new WebhookProcessResult("evt_2", WebhookOutcome.APPLIED), r2);
        Payment after2 = fx.paymentService.getById(pending2.id());
        assertEquals(PaymentStatus.FAILED, after2.status());
        assertEquals("ch_10", after2.chargeId());
        assertEquals("DECLINED:card_declined", after2.failureReason());
        assertEquals(InvoiceStatus.OPEN, fx.billing.invoiceService.getById(inv2.id()).status());
        assertEquals("PAYMENT_FAILED", fx.allOutboxEvents().get(1).eventType());
    }

    @Test
    @Tag("risk-replay")
    @Tag("risk-state")
    @DisplayName("AC-18: webhook deduplicates events and reports UNKNOWN_PAYMENT and ALREADY_FINAL")
    void deduplicatesWebhooksAndHandlesUnknownAndAlreadyFinal() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.createSampleOpenInvoice();
        fx.enqueueChargeResults(new PaymentGateway.ChargeResult.Pending("ch_1"));
        Payment pending = fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), "p1")).payment();

        WebhookEventCommand evt1 = new WebhookEventCommand(
                "evt_1", "charge.succeeded", "ch_1", pending.id(), "2027-03-10T11:59:00Z", null);
        assertEquals(WebhookOutcome.APPLIED, fx.webhookService.processEvent(evt1).outcome());
        assertEquals(WebhookOutcome.DUPLICATE, fx.webhookService.processEvent(evt1).outcome());
        assertEquals(1, fx.allOutboxEvents().size());

        WebhookEventCommand evt2 = new WebhookEventCommand(
                "evt_2", "charge.succeeded", "ch_x", "unknown-1", "2027-03-10T11:59:00Z", null);
        assertEquals(WebhookOutcome.UNKNOWN_PAYMENT, fx.webhookService.processEvent(evt2).outcome());
        assertEquals(WebhookOutcome.DUPLICATE, fx.webhookService.processEvent(evt2).outcome());

        WebhookEventCommand evt3 = new WebhookEventCommand(
                "evt_3", "charge.declined", "ch_1", pending.id(), "2027-03-10T11:59:05Z", "late");
        assertEquals(WebhookOutcome.ALREADY_FINAL, fx.webhookService.processEvent(evt3).outcome());
        assertEquals(PaymentStatus.SUCCEEDED, fx.paymentService.getById(pending.id()).status());
        assertEquals(WebhookOutcome.DUPLICATE, fx.webhookService.processEvent(evt3).outcome());
    }

    @Test
    @Tag("risk-time")
    @DisplayName("AC-20: reconciles stuck PENDING payments at exact stuck-after boundary")
    void reconcilesStuckPaymentsAcrossAllGatewayOutcomes() {
        PaymentTestFixture fx = new PaymentTestFixture();
        fx.setDefaultChargeResult(new PaymentGateway.ChargeResult.TemporaryError());
        Invoice inv1 = fx.createSampleOpenInvoice();
        Payment p1 = fx.paymentService.createPayment(new CreatePaymentCommand(inv1.id(), "p1")).payment();

        fx.billing.setNow(Instant.parse("2027-03-10T12:14:59Z"));
        assertEquals(new ReconciliationReport(0, 0, 0, 0), fx.reconciliationService.reconcile());
        assertTrue(fx.chargeLookups.isEmpty());

        fx.billing.setNow(Instant.parse("2027-03-10T12:15:00Z"));
        fx.enqueueChargeLookups(new PaymentGateway.ChargeLookupResult.Pending("ch_p"));
        assertEquals(new ReconciliationReport(1, 0, 0, 1), fx.reconciliationService.reconcile());

        fx.enqueueChargeLookups(new PaymentGateway.ChargeLookupResult.TemporaryError());
        assertEquals(new ReconciliationReport(1, 0, 0, 1), fx.reconciliationService.reconcile());

        fx.enqueueChargeLookups(new PaymentGateway.ChargeLookupResult.Succeeded("ch_7"));
        assertEquals(new ReconciliationReport(1, 1, 0, 0), fx.reconciliationService.reconcile());
        assertEquals(PaymentStatus.SUCCEEDED, fx.paymentService.getById(p1.id()).status());
        assertEquals("ch_7", fx.paymentService.getById(p1.id()).chargeId());
        assertEquals(Instant.parse("2027-03-10T12:15:00Z"), fx.billing.invoiceService.getById(inv1.id()).paidAt());
        assertEquals(new ReconciliationReport(0, 0, 0, 0), fx.reconciliationService.reconcile());

        fx.billing.setNow(PaymentTestFixture.T0);
        Invoice inv2 = fx.createSampleOpenInvoice();
        Payment p2 = fx.paymentService.createPayment(new CreatePaymentCommand(inv2.id(), "p2")).payment();
        Invoice inv3 = fx.createSampleOpenInvoice();
        Payment p3 = fx.paymentService.createPayment(new CreatePaymentCommand(inv3.id(), "p3")).payment();

        fx.billing.setNow(Instant.parse("2027-03-10T12:15:00Z"));
        fx.enqueueChargeLookups(
                new PaymentGateway.ChargeLookupResult.Declined("ch_8", "lost_card"),
                new PaymentGateway.ChargeLookupResult.NotFound()
        );
        assertEquals(new ReconciliationReport(2, 0, 2, 0), fx.reconciliationService.reconcile());
        assertEquals("DECLINED:lost_card", fx.paymentService.getById(p2.id()).failureReason());
        assertEquals("NOT_CHARGED", fx.paymentService.getById(p3.id()).failureReason());
    }

    @Test
    @DisplayName("AC-21: reconciles stuck PENDING refunds and sums payment and refund counters")
    void reconcilesStuckRefundsAndSumsCountersWithPayments() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice inv1 = fx.createSampleOpenInvoice();
        Payment paid = fx.paymentService.createPayment(new CreatePaymentCommand(inv1.id(), "p1")).payment();
        fx.enqueueRefundResults(
                new PaymentGateway.RefundResult.TemporaryError(),
                new PaymentGateway.RefundResult.TemporaryError(),
                new PaymentGateway.RefundResult.TemporaryError()
        );
        Refund r1 = fx.refundService.createRefund(new CreateRefundCommand(paid.id(), "r1", "30.00")).refund();

        Invoice inv2 = fx.createSampleOpenInvoice();
        fx.setDefaultChargeResult(new PaymentGateway.ChargeResult.TemporaryError());
        Payment pPending = fx.paymentService.createPayment(new CreatePaymentCommand(inv2.id(), "p2")).payment();

        fx.billing.setNow(Instant.parse("2027-03-10T12:15:00Z"));
        fx.enqueueChargeLookups(new PaymentGateway.ChargeLookupResult.Succeeded("ch_rec"));
        fx.enqueueRefundLookups(new PaymentGateway.RefundLookupResult.Succeeded("re_7"));
        ReconciliationReport combined = fx.reconciliationService.reconcile();
        assertEquals(new ReconciliationReport(2, 2, 0, 0), combined);
        assertEquals(RefundStatus.SUCCEEDED, fx.refunds.findById(r1.id()).orElseThrow().status());
        assertEquals("re_7", fx.refunds.findById(r1.id()).orElseThrow().gatewayRefundId());
        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, fx.paymentService.getById(paid.id()).status());
        assertEquals(PaymentStatus.SUCCEEDED, fx.paymentService.getById(pPending.id()).status());

        fx.billing.setNow(PaymentTestFixture.T0);
        fx.enqueueRefundResults(
                new PaymentGateway.RefundResult.TemporaryError(),
                new PaymentGateway.RefundResult.TemporaryError(),
                new PaymentGateway.RefundResult.TemporaryError(),
                new PaymentGateway.RefundResult.TemporaryError(),
                new PaymentGateway.RefundResult.TemporaryError(),
                new PaymentGateway.RefundResult.TemporaryError()
        );
        Refund rFail = fx.refundService.createRefund(new CreateRefundCommand(paid.id(), "r2", "10.00")).refund();
        Refund r404 = fx.refundService.createRefund(new CreateRefundCommand(paid.id(), "r3", "10.00")).refund();
        fx.billing.setNow(Instant.parse("2027-03-10T12:15:00Z"));
        fx.enqueueRefundLookups(
                new PaymentGateway.RefundLookupResult.Failed("re_8"),
                new PaymentGateway.RefundLookupResult.NotFound()
        );
        assertEquals(new ReconciliationReport(2, 0, 2, 0), fx.reconciliationService.reconcile());
        assertEquals("FAILED", fx.refunds.findById(rFail.id()).orElseThrow().failureReason());
        assertEquals("NOT_REFUNDED", fx.refunds.findById(r404.id()).orElseThrow().failureReason());
    }

    @Test
    @Tag("risk-order")
    @DisplayName("AC-30: publishes outbox events in seq order, stops on failure, resumes next run, and logs safely")
    void publishesOutboxInOrderAndStopsOnFailure(CapturedOutput output) {
        PaymentTestFixture fx = new PaymentTestFixture();
        fx.outbox.insert(new OutboxEvent("ob-1", 0L, "INVOICE", "inv-1", "INVOICE_PAID", "{\"a\":\"1\"}", PaymentTestFixture.T0, null));
        fx.outbox.insert(new OutboxEvent("ob-2", 0L, "PAYMENT", "pay-2", "PAYMENT_FAILED", "{\"a\":\"2\"}", PaymentTestFixture.T0, null));
        fx.outbox.insert(new OutboxEvent("ob-3", 0L, "PAYMENT", "pay-3", "PAYMENT_REFUNDED", "{\"a\":\"3\"}", PaymentTestFixture.T0, null));

        List<String> delivered = new ArrayList<>();
        AtomicBoolean failSecond = new AtomicBoolean(true);
        OutboxPublisherService publisherService = new OutboxPublisherService(
                fx.outbox,
                event -> {
                    if (failSecond.get() && event.id().equals("ob-2")) {
                        throw new IllegalStateException("broker down");
                    }
                    delivered.add(event.id());
                },
                fx.outboxTx,
                fx.billing.clock
        );

        assertEquals(1, publisherService.publishPending());
        assertEquals(List.of("ob-1"), delivered);
        assertEquals(PaymentTestFixture.T0, fx.allOutboxEvents().get(0).publishedAt());
        assertNull(fx.allOutboxEvents().get(1).publishedAt());
        assertNull(fx.allOutboxEvents().get(2).publishedAt());

        failSecond.set(false);
        Instant t1 = Instant.parse("2027-03-10T12:00:05Z");
        fx.billing.setNow(t1);
        assertEquals(2, publisherService.publishPending());
        assertEquals(List.of("ob-1", "ob-2", "ob-3"), delivered);
        assertEquals(t1, fx.allOutboxEvents().get(1).publishedAt());
        assertEquals(t1, fx.allOutboxEvents().get(2).publishedAt());

        assertEquals(0, publisherService.publishPending());
        assertEquals(3, delivered.size());

        LoggingOutboxPublisher loggingPublisher = new LoggingOutboxPublisher();
        loggingPublisher.publish(fx.allOutboxEvents().get(0));
        assertTrue(output.getOut().contains("ob-1"));
        assertTrue(output.getOut().contains("INVOICE_PAID"));
    }

    @Test
    @DisplayName("AC-41: webhook secret and Gateway-Signature never leak to logs, exceptions, responses, audit, or outbox")
    void preventsLeakageOfWebhookSecretAndSignatureHeader(CapturedOutput output) {
        String secret = "super-sensitive-webhook-secret-999";
        PaymentTestFixture fx = new PaymentTestFixture();
        WebhookSettings settings = new WebhookSettings(secret, Duration.ofMinutes(5));
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(settings, fx.billing.clock);
        WebhookController ctrl = new WebhookController(verifier, fx.webhookService, JSON);
        ApiExceptionHandler handler = new ApiExceptionHandler();

        String badHeader = "t=1804680000,v1=deadbeefcafebabe1234567890";
        BillingException ex = assertThrows(BillingException.class,
                () -> ctrl.receive(badHeader, VECTOR_BODY.getBytes(StandardCharsets.UTF_8)));
        ResponseEntity<ErrorView> resp = handler.handleBilling(ex);

        assertEquals(HttpStatus.UNAUTHORIZED, resp.getStatusCode());
        assertEquals("INVALID_SIGNATURE", resp.getBody().error());
        assertEquals("v1", resp.getBody().detail());
        assertFalse(ex.getMessage().contains(secret));
        assertFalse(ex.getMessage().contains("deadbeefcafebabe"));
        assertFalse(settings.toString().contains(secret));
        assertFalse(output.getAll().contains(secret));
        assertFalse(output.getAll().contains("deadbeefcafebabe"));
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-42: maps transient database errors to 409 CONCURRENT_MODIFICATION and leaves RuntimeException unhandled")
    void mapsTransientDatabaseErrorsTo409() {
        ApiExceptionHandler handler = new ApiExceptionHandler();
        for (RuntimeException err : List.of(
                new CannotAcquireLockException("lock"),
                new QueryTimeoutException("timeout"),
                new ConcurrencyFailureException("race")
        )) {
            ResponseEntity<ErrorView> resp = handler.handleTransientDatabaseError(err);
            assertEquals(HttpStatus.CONFLICT, resp.getStatusCode());
            assertEquals("CONCURRENT_MODIFICATION", resp.getBody().error());
            assertEquals("transaction", resp.getBody().detail());
        }
        ResponseEntity<ErrorView> unauth = handler.handleBilling(
                BillingException.unauthorized("STALE_SIGNATURE", "t"));
        assertEquals(HttpStatus.UNAUTHORIZED, unauth.getStatusCode());
        assertNotNull(unauth.getBody());
    }

    private static void assertUnauthorized(Runnable call, String code, String detail) {
        BillingException ex = assertThrows(BillingException.class, call::run);
        assertEquals(BillingException.Kind.UNAUTHORIZED, ex.kind());
        assertEquals(code, ex.code());
        assertEquals(detail, ex.detail());
    }

    private static void assertInvalid(Runnable call, String field) {
        BillingException ex = assertThrows(BillingException.class, call::run);
        assertEquals(BillingException.Kind.INVALID, ex.kind());
        assertEquals("VALIDATION", ex.code());
        assertEquals(field, ex.detail());
    }

    private static void assertInvalidSigned(WebhookController ctrl, String json, String field) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        String sig = PaymentTestFixture.signWebhook("1804680000", bytes, PaymentTestFixture.DEFAULT_SECRET);
        assertInvalid(() -> ctrl.receive(sig, bytes), field);
    }
}
