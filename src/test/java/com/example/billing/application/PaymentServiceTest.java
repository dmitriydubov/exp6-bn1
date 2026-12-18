package com.example.billing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.web.PaymentController;
import com.example.billing.adapter.web.PaymentViews.CreatePaymentRequest;
import com.example.billing.adapter.web.PaymentViews.CreateRefundRequest;
import com.example.billing.adapter.web.PaymentViews.PaymentView;
import com.example.billing.adapter.web.PaymentViews.RefundView;
import com.example.billing.adapter.web.RefundController;
import com.example.billing.domain.AuditEvent;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentPolicy;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PaymentServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    @DisplayName("AC-1: creates payment, marks invoice paid, writes outbox and audit")
    void createsSucceededPaymentMarksInvoicePaidAndWritesOutboxAndAudit() throws Exception {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.createSampleOpenInvoice();

        PaymentWriteResult result = fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), "pay-1"));

        assertFalse(result.replayed());
        Payment payment = result.payment();
        assertEquals(invoice.id(), payment.invoiceId());
        assertEquals(invoice.accountId(), payment.accountId());
        assertEquals("120.50", payment.amount().toString());
        assertEquals("0.00", payment.refundedAmount().toString());
        assertEquals(PaymentStatus.SUCCEEDED, payment.status());
        assertEquals("ch_1", payment.chargeId());
        assertNull(payment.failureReason());
        assertEquals(1, payment.attempts());
        assertEquals(PaymentTestFixture.T0, payment.createdAt());
        assertEquals(PaymentTestFixture.T0, payment.updatedAt());

        Invoice paid = fx.billing.invoiceService.getById(invoice.id());
        assertEquals(InvoiceStatus.PAID, paid.status());
        assertEquals(PaymentTestFixture.T0, paid.paidAt());

        assertEquals(1, fx.allOutboxEvents().size());
        OutboxEvent outbox = fx.allOutboxEvents().get(0);
        assertEquals("INVOICE", outbox.aggregateType());
        assertEquals(invoice.id(), outbox.aggregateId());
        assertEquals("INVOICE_PAID", outbox.eventType());
        JsonNode payload = JSON.readTree(outbox.payload());
        assertEquals(invoice.id(), payload.get("invoiceId").asString());
        assertEquals(invoice.accountId(), payload.get("accountId").asString());
        assertEquals(invoice.subscriptionId(), payload.get("subscriptionId").asString());
        assertEquals(payment.id(), payload.get("paymentId").asString());
        assertEquals("120.50", payload.get("amount").asString());
        assertEquals(PaymentTestFixture.T0.toString(), payload.get("paidAt").asString());

        List<AuditEvent> paymentAudit = fx.billing.auditService.listByEntity("PAYMENT", payment.id());
        assertEquals(1, paymentAudit.size());
        assertEquals("PAYMENT_SUCCEEDED", paymentAudit.get(0).eventType());
        assertEquals("invoiceId=" + invoice.id() + ",amount=120.50,chargeId=ch_1", paymentAudit.get(0).payload());

        List<AuditEvent> invoiceAudit = fx.billing.auditService.listByEntity("INVOICE", invoice.id());
        assertEquals("INVOICE_PAID", invoiceAudit.get(invoiceAudit.size() - 1).eventType());
    }

    @Test
    @DisplayName("AC-4: declined payment fails with reason and allows retry with new key")
    void handlesDeclinedChargeAndAllowsSubsequentPayment() throws Exception {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.createSampleOpenInvoice();
        fx.enqueueChargeResults(
                new PaymentGateway.ChargeResult.Declined("ch_3", "insufficient_funds"),
                new PaymentGateway.ChargeResult.Declined("ch_4", null),
                new PaymentGateway.ChargeResult.Succeeded("ch_5")
        );

        PaymentWriteResult first = fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), "pay-1"));
        assertEquals(PaymentStatus.FAILED, first.payment().status());
        assertEquals("ch_3", first.payment().chargeId());
        assertEquals("DECLINED:insufficient_funds", first.payment().failureReason());
        assertEquals(1, first.payment().attempts());
        assertEquals(InvoiceStatus.OPEN, fx.billing.invoiceService.getById(invoice.id()).status());
        assertNull(fx.billing.invoiceService.getById(invoice.id()).paidAt());
        JsonNode failedPayload = JSON.readTree(fx.allOutboxEvents().get(0).payload());
        assertEquals("PAYMENT_FAILED", fx.allOutboxEvents().get(0).eventType());
        assertEquals("DECLINED:insufficient_funds", failedPayload.get("reason").asString());

        PaymentWriteResult nullDecline = fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), "pay-null"));
        assertEquals("DECLINED:", nullDecline.payment().failureReason());

        PaymentWriteResult second = fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), "pay-2"));
        assertEquals(PaymentStatus.SUCCEEDED, second.payment().status());
        assertEquals(InvoiceStatus.PAID, fx.billing.invoiceService.getById(invoice.id()).status());
    }

    @ParameterizedTest(name = "AC-5: gateway rejection {0} fails without retries")
    @ValueSource(ints = {400, 409, 422})
    @DisplayName("AC-5: gateway rejection 400, 409, 422 fails without retries")
    void failsWithoutRetriesOnGatewayRejections(int statusCode) {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.createSampleOpenInvoice();
        fx.setDefaultChargeResult(new PaymentGateway.ChargeResult.Rejected(statusCode));

        PaymentWriteResult result = fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), "pay-rej"));

        assertEquals(1, fx.chargeRequests.size());
        assertTrue(fx.recordedSleeps.isEmpty());
        assertEquals(PaymentStatus.FAILED, result.payment().status());
        assertEquals("GATEWAY_REJECTED:" + statusCode, result.payment().failureReason());
        assertEquals(1, result.payment().attempts());
        assertEquals(InvoiceStatus.OPEN, fx.billing.invoiceService.getById(invoice.id()).status());
        assertEquals(1, fx.allOutboxEvents().size());
        assertEquals("PAYMENT_FAILED", fx.allOutboxEvents().get(0).eventType());
        assertTrue(fx.allOutboxEvents().get(0).payload().contains("GATEWAY_REJECTED:" + statusCode));
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-7: exhausted retries keep payment PENDING and max-attempts=1 does single call")
    void keepsPaymentPendingWhenRetriesExhaustedOrInterrupted() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice inv1 = fx.createSampleOpenInvoice();
        fx.setDefaultChargeResult(new PaymentGateway.ChargeResult.TemporaryError());

        PaymentWriteResult exhausted = fx.paymentService.createPayment(new CreatePaymentCommand(inv1.id(), "pay-1"));
        assertEquals(3, fx.chargeRequests.size());
        assertEquals(PaymentStatus.PENDING, exhausted.payment().status());
        assertNull(exhausted.payment().chargeId());
        assertNull(exhausted.payment().failureReason());
        assertEquals(3, exhausted.payment().attempts());
        assertEquals(InvoiceStatus.OPEN, fx.billing.invoiceService.getById(inv1.id()).status());
        assertTrue(fx.allOutboxEvents().isEmpty());

        PaymentTestFixture singleFx = new PaymentTestFixture();
        Invoice inv2 = singleFx.createSampleOpenInvoice();
        singleFx.setDefaultChargeResult(new PaymentGateway.ChargeResult.TemporaryError());
        singleFx.paymentService = new PaymentService(
                singleFx.paymentTx, singleFx.payments, singleFx.billing.invoices,
                singleFx.gateway, singleFx.sleeper, new RetrySettings(1, Duration.ofMillis(200)));

        PaymentWriteResult single = singleFx.paymentService.createPayment(new CreatePaymentCommand(inv2.id(), "pay-1"));
        assertEquals(1, singleFx.chargeRequests.size());
        assertEquals(1, single.payment().attempts());
        assertEquals(PaymentStatus.PENDING, single.payment().status());

        PaymentTestFixture intFx = new PaymentTestFixture();
        Invoice inv3 = intFx.createSampleOpenInvoice();
        intFx.setDefaultChargeResult(new PaymentGateway.ChargeResult.TemporaryError());
        intFx.setInterruptOnSleepIndex(0);
        try {
            PaymentWriteResult interrupted = intFx.paymentService.createPayment(new CreatePaymentCommand(inv3.id(), "pay-1"));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(1, interrupted.payment().attempts());
            assertEquals(PaymentStatus.PENDING, interrupted.payment().status());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("AC-8: retry backoff doubles per attempt and stops on final result or rejection")
    void recordsExponentialBackoffWithoutMovingClock() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice inv1 = fx.createSampleOpenInvoice();
        fx.setDefaultChargeResult(new PaymentGateway.ChargeResult.TemporaryError());
        fx.paymentService.createPayment(new CreatePaymentCommand(inv1.id(), "pay-def"));
        assertEquals(List.of(Duration.ofMillis(200), Duration.ofMillis(400)), fx.recordedSleeps);
        assertEquals(PaymentTestFixture.T0, fx.billing.clock.instant());

        PaymentTestFixture fx5 = new PaymentTestFixture();
        Invoice inv2 = fx5.createSampleOpenInvoice();
        fx5.setDefaultChargeResult(new PaymentGateway.ChargeResult.TemporaryError());
        fx5.paymentService = new PaymentService(
                fx5.paymentTx, fx5.payments, fx5.billing.invoices,
                fx5.gateway, fx5.sleeper, new RetrySettings(5, Duration.ofMillis(100)));
        fx5.paymentService.createPayment(new CreatePaymentCommand(inv2.id(), "pay-5"));
        assertEquals(
                List.of(Duration.ofMillis(100), Duration.ofMillis(200), Duration.ofMillis(400), Duration.ofMillis(800)),
                fx5.recordedSleeps
        );

        PaymentTestFixture fxStop = new PaymentTestFixture();
        Invoice inv3 = fxStop.createSampleOpenInvoice();
        fxStop.enqueueChargeResults(
                new PaymentGateway.ChargeResult.TemporaryError(),
                new PaymentGateway.ChargeResult.Rejected(422)
        );
        fxStop.paymentService.createPayment(new CreatePaymentCommand(inv3.id(), "pay-stop"));
        assertEquals(List.of(Duration.ofMillis(200)), fxStop.recordedSleeps);
        assertEquals(2, fxStop.chargeRequests.size());
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-10: replays existing payment idempotently including trimmed key and PAID invoice")
    void replaysPaymentIdempotentlyForSucceededAndFailed() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice inv1 = fx.createSampleOpenInvoice();
        PaymentWriteResult first = fx.paymentService.createPayment(new CreatePaymentCommand(inv1.id(), "pay-1"));
        int outboxCount = fx.allOutboxEvents().size();
        int auditCount = fx.billing.auditService.listByEntity("PAYMENT", first.payment().id()).size();

        PaymentWriteResult replay = fx.paymentService.createPayment(new CreatePaymentCommand(inv1.id(), " pay-1 "));
        assertTrue(replay.replayed());
        assertEquals(first.payment().id(), replay.payment().id());
        assertEquals(PaymentStatus.SUCCEEDED, replay.payment().status());
        assertEquals(1, fx.chargeRequests.size());
        assertEquals(outboxCount, fx.allOutboxEvents().size());
        assertEquals(auditCount, fx.billing.auditService.listByEntity("PAYMENT", first.payment().id()).size());

        Invoice inv2 = fx.createSampleOpenInvoice();
        fx.enqueueChargeResults(new PaymentGateway.ChargeResult.Declined("ch_dec", "declined"));
        PaymentWriteResult failed = fx.paymentService.createPayment(new CreatePaymentCommand(inv2.id(), "pay-f"));
        PaymentWriteResult failedReplay = fx.paymentService.createPayment(new CreatePaymentCommand(inv2.id(), "pay-f"));
        assertTrue(failedReplay.replayed());
        assertEquals(failed.payment().id(), failedReplay.payment().id());
        assertEquals(PaymentStatus.FAILED, failedReplay.payment().status());
        assertEquals(2, fx.chargeRequests.size());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-state")
    @DisplayName("AC-11: validates payment inputs and enforces error check order")
    void validatesPaymentInputAndEnforcesErrorOrder() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.createSampleOpenInvoice();

        assertRefusal(() -> fx.paymentService.createPayment(new CreatePaymentCommand("bad id", null)),
                BillingException.Kind.INVALID, "VALIDATION", "invoiceId");
        for (String badKey : new String[]{null, "", "   ", "k".repeat(65), "bad key"}) {
            assertRefusal(() -> fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), badKey)),
                    BillingException.Kind.INVALID, "VALIDATION", "idempotencyKey");
        }
        assertRefusal(() -> fx.paymentService.createPayment(new CreatePaymentCommand("missing-inv", "bad key")),
                BillingException.Kind.INVALID, "VALIDATION", "idempotencyKey");
        assertRefusal(() -> fx.paymentService.createPayment(new CreatePaymentCommand("missing-inv", "k".repeat(64))),
                BillingException.Kind.NOT_FOUND, "NOT_FOUND", "missing-inv");

        Invoice paidInv = fx.createSampleOpenInvoice();
        fx.billing.invoiceService.pay(paidInv.id());
        assertRefusal(() -> fx.paymentService.createPayment(new CreatePaymentCommand(paidInv.id(), "pay-1")),
                BillingException.Kind.UNPROCESSABLE, "INVOICE_NOT_OPEN", "PAID");

        Invoice voidInv = fx.createSampleOpenInvoice();
        fx.billing.invoiceService.voidInvoice(voidInv.id());
        assertRefusal(() -> fx.paymentService.createPayment(new CreatePaymentCommand(voidInv.id(), "pay-1")),
                BillingException.Kind.UNPROCESSABLE, "INVOICE_NOT_OPEN", "VOID");

        assertTrue(fx.chargeRequests.isEmpty());

        fx.enqueueChargeResults(new PaymentGateway.ChargeResult.Pending("ch_pend"));
        Payment pending = fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), "k".repeat(64))).payment();
        assertRefusal(() -> fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), "other-key")),
                BillingException.Kind.CONFLICT, "PAYMENT_IN_PROGRESS", pending.id());
        assertEquals(1, fx.chargeRequests.size());
    }

    @Test
    @Tag("risk-state")
    @Tag("risk-contract")
    @DisplayName("AC-13: blocks manual pay and void while payment is PENDING and allows otherwise")
    void guardsManualPayAndVoidAgainstPendingPayments() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invPending = fx.createSampleOpenInvoice();
        fx.enqueueChargeResults(new PaymentGateway.ChargeResult.Pending("ch_p"));
        Payment pending = fx.paymentService.createPayment(new CreatePaymentCommand(invPending.id(), "p1")).payment();

        assertRefusal(() -> fx.billing.invoiceService.pay(invPending.id()),
                BillingException.Kind.CONFLICT, "PAYMENT_IN_PROGRESS", pending.id());
        assertRefusal(() -> fx.billing.invoiceService.voidInvoice(invPending.id()),
                BillingException.Kind.CONFLICT, "PAYMENT_IN_PROGRESS", pending.id());
        assertEquals(InvoiceStatus.OPEN, fx.billing.invoiceService.getById(invPending.id()).status());

        Invoice invClean = fx.createSampleOpenInvoice();
        Invoice paid = fx.billing.invoiceService.pay(invClean.id());
        assertEquals(InvoiceStatus.PAID, paid.status());
        assertEquals(PaymentTestFixture.T0, paid.paidAt());
        assertTrue(fx.allOutboxEvents().isEmpty());
        assertRefusal(() -> fx.billing.invoiceService.pay(invClean.id()),
                BillingException.Kind.UNPROCESSABLE, "INVOICE_NOT_OPEN", "PAID");

        Invoice invFailedPay = fx.createSampleOpenInvoice();
        fx.enqueueChargeResults(new PaymentGateway.ChargeResult.Declined("ch_f", "err"));
        fx.paymentService.createPayment(new CreatePaymentCommand(invFailedPay.id(), "p-fail"));
        Invoice voided = fx.billing.invoiceService.voidInvoice(invFailedPay.id());
        assertEquals(InvoiceStatus.VOID, voided.status());
    }

    @Test
    @Tag("risk-race")
    @Tag("risk-state")
    @DisplayName("AC-37: conditional transition from PENDING skips side effects when already closed")
    void skipsSideEffectsWhenConditionalTransitionFailsForPaymentAndRefund() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.createSampleOpenInvoice();
        PaymentController paymentCtrl = new PaymentController(fx.paymentService);
        RefundController refundCtrl = new RefundController(fx.refundService);

        Payment initialPending = PaymentPolicy.newPendingPayment("pay-raced", invoice, "k-race", PaymentTestFixture.T0);
        Payment winner = PaymentPolicy.markPaymentSucceeded(initialPending, "ch_webhook", 0, PaymentTestFixture.T0);
        fx.payments.insertIfAbsent(initialPending);
        fx.simulatePaymentUpdateRace(winner);

        Payment result = fx.paymentTx.recordChargeOutcome(
                invoice.id(), initialPending.id(), new PaymentGateway.ChargeResult.Succeeded("ch_late"), 1);
        assertEquals(PaymentStatus.SUCCEEDED, result.status());
        assertEquals("ch_webhook", result.chargeId());
        assertEquals(InvoiceStatus.OPEN, fx.billing.invoiceService.getById(invoice.id()).status());
        assertTrue(fx.allOutboxEvents().isEmpty());
        assertTrue(fx.billing.auditService.listByEntity("PAYMENT", initialPending.id()).isEmpty());

        Invoice inv2 = fx.createSampleOpenInvoice();
        fx.enqueueChargeResults(new PaymentGateway.ChargeResult.Succeeded("ch_ok"));
        Payment paidPayment = paymentCtrl.create(inv2.id(), new CreatePaymentRequest("k-ok")).getBody().id() != null
                ? fx.paymentService.listByInvoice(inv2.id()).get(0) : null;
        int outboxBefore = fx.allOutboxEvents().size();
        int auditBefore = fx.billing.auditService.listByEntity("PAYMENT", paidPayment.id()).size();

        Refund pendingRefund = PaymentPolicy.newPendingRefund(
                "ref-raced", paidPayment.id(), "rk-1", com.example.billing.domain.Money.parse("20.00"), PaymentTestFixture.T0);
        Refund refundWinner = PaymentPolicy.markRefundSucceeded(pendingRefund, "re_rec", PaymentTestFixture.T0);
        fx.refunds.insertIfAbsent(pendingRefund);
        fx.simulateRefundUpdateRace(refundWinner);

        Refund refResult = fx.refundTx.recordRefundOutcome(
                paidPayment.id(), pendingRefund.id(), new PaymentGateway.RefundResult.Succeeded("re_late"));
        assertEquals(RefundStatus.SUCCEEDED, refResult.status());
        assertEquals("re_rec", refResult.gatewayRefundId());
        assertEquals("0.00", fx.paymentService.getById(paidPayment.id()).refundedAmount().toString());
        assertEquals(outboxBefore, fx.allOutboxEvents().size());
        assertEquals(auditBefore, fx.billing.auditService.listByEntity("PAYMENT", paidPayment.id()).size());

        ResponseEntity<PaymentView> closedResp = paymentCtrl.create(inv2.id(), new CreatePaymentRequest("k-ok"));
        assertEquals(HttpStatus.OK, closedResp.getStatusCode());
        ResponseEntity<RefundView> newRefResp = refundCtrl.create(paidPayment.id(), new CreateRefundRequest("rk-2", "10.00"));
        assertEquals(HttpStatus.CREATED, newRefResp.getStatusCode());

        PaymentTestFixture fxRace = new PaymentTestFixture();
        Invoice invRace = fxRace.createSampleOpenInvoice();
        fxRace.paymentService = new PaymentService(fxRace.paymentTx, fxRace.payments, fxRace.billing.invoices,
                new PaymentGateway() {
                    @Override
                    public ChargeResult createCharge(ChargeRequest request) {
                        Payment cur = fxRace.payments.findById(request.paymentId()).orElseThrow();
                        fxRace.simulatePaymentUpdateRace(
                                PaymentPolicy.markPaymentSucceeded(cur, "ch_win", 0, PaymentTestFixture.T0));
                        return new ChargeResult.Succeeded("ch_lose");
                    }

                    @Override
                    public ChargeLookupResult getChargeByMerchantReference(String paymentId) {
                        return new ChargeLookupResult.NotFound();
                    }

                    @Override
                    public RefundResult createRefund(RefundRequest request) {
                        Refund cur = fxRace.refunds.findById(request.refundId()).orElseThrow();
                        fxRace.simulateRefundUpdateRace(
                                PaymentPolicy.markRefundSucceeded(cur, "re_win", PaymentTestFixture.T0));
                        return new RefundResult.Succeeded("re_lose");
                    }

                    @Override
                    public RefundLookupResult getRefundByMerchantReference(String refundId) {
                        return new RefundLookupResult.NotFound();
                    }
                },
                fxRace.sleeper, new RetrySettings(3, Duration.ofMillis(200)));
        ResponseEntity<PaymentView> racedPayResp = new PaymentController(fxRace.paymentService)
                .create(invRace.id(), new CreatePaymentRequest("k-r"));
        assertEquals(HttpStatus.CREATED, racedPayResp.getStatusCode());
        assertEquals("SUCCEEDED", racedPayResp.getBody().status());
        assertEquals("ch_win", racedPayResp.getBody().chargeId());
        assertFalse(racedPayResp.getBody().replayed());
        assertEquals(InvoiceStatus.OPEN, fxRace.billing.invoiceService.getById(invRace.id()).status());
        assertTrue(fxRace.allOutboxEvents().isEmpty());

        fxRace.refundService = new RefundService(fxRace.refundTx, fxRace.payments, fxRace.refunds,
                new PaymentGateway() {
                    @Override
                    public ChargeResult createCharge(ChargeRequest request) {
                        return new ChargeResult.Succeeded("ch_x");
                    }

                    @Override
                    public ChargeLookupResult getChargeByMerchantReference(String paymentId) {
                        return new ChargeLookupResult.NotFound();
                    }

                    @Override
                    public RefundResult createRefund(RefundRequest request) {
                        Refund cur = fxRace.refunds.findById(request.refundId()).orElseThrow();
                        fxRace.simulateRefundUpdateRace(
                                PaymentPolicy.markRefundSucceeded(cur, "re_win", PaymentTestFixture.T0));
                        return new RefundResult.Succeeded("re_lose");
                    }

                    @Override
                    public RefundLookupResult getRefundByMerchantReference(String refundId) {
                        return new RefundLookupResult.NotFound();
                    }
                },
                fxRace.sleeper, new RetrySettings(3, Duration.ofMillis(200)));
        ResponseEntity<RefundView> racedRefResp = new RefundController(fxRace.refundService)
                .create(racedPayResp.getBody().id(), new CreateRefundRequest("rk-r", "15.00"));
        assertEquals(HttpStatus.CREATED, racedRefResp.getStatusCode());
        assertEquals("SUCCEEDED", racedRefResp.getBody().status());
        assertEquals("re_win", racedRefResp.getBody().gatewayRefundId());
        assertFalse(racedRefResp.getBody().replayed());
        assertEquals("0.00", fxRace.payments.findById(racedPayResp.getBody().id()).orElseThrow().refundedAmount().toString());
        assertTrue(fxRace.allOutboxEvents().isEmpty());
    }

    private static void assertRefusal(Runnable call, BillingException.Kind kind, String code, String detail) {
        BillingException ex = assertThrows(BillingException.class, call::run);
        assertEquals(kind, ex.kind());
        assertEquals(code, ex.code());
        assertEquals(detail, ex.detail());
    }
}
