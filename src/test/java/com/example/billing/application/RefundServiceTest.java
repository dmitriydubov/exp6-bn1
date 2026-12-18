package com.example.billing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.domain.AuditEvent;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class RefundServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    @Tag("risk-money")
    @DisplayName("AC-23: partial and full refunds update payment status, outbox, and audit")
    void processesPartialAndFullRefundsAndBlocksOverRefund() throws Exception {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.createSampleOpenInvoice();
        Payment payment = fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();
        fx.enqueueRefundResults(
                new PaymentGateway.RefundResult.Succeeded("re_1"),
                new PaymentGateway.RefundResult.Succeeded("re_2")
        );

        RefundWriteResult r1 = fx.refundService.createRefund(new CreateRefundCommand(payment.id(), "ref-1", "30.00"));
        assertFalse(r1.replayed());
        assertEquals(RefundStatus.SUCCEEDED, r1.refund().status());
        assertEquals("re_1", r1.refund().gatewayRefundId());
        assertEquals("30.00", r1.refund().amount().toString());
        assertNull(r1.refund().failureReason());

        Payment afterFirst = fx.paymentService.getById(payment.id());
        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, afterFirst.status());
        assertEquals("30.00", afterFirst.refundedAmount().toString());
        assertEquals(InvoiceStatus.PAID, fx.billing.invoiceService.getById(invoice.id()).status());

        OutboxEvent outbox = fx.allOutboxEvents().get(fx.allOutboxEvents().size() - 1);
        assertEquals("PAYMENT", outbox.aggregateType());
        assertEquals(payment.id(), outbox.aggregateId());
        assertEquals("PAYMENT_REFUNDED", outbox.eventType());
        JsonNode p1 = JSON.readTree(outbox.payload());
        assertEquals(payment.id(), p1.get("paymentId").asString());
        assertEquals(r1.refund().id(), p1.get("refundId").asString());
        assertEquals("30.00", p1.get("amount").asString());
        assertEquals("30.00", p1.get("refundedTotal").asString());

        List<AuditEvent> audit = fx.billing.auditService.listByEntity("PAYMENT", payment.id());
        assertEquals("PAYMENT_REFUNDED", audit.get(audit.size() - 1).eventType());
        assertEquals("refundId=" + r1.refund().id() + ",amount=30.00,refundedTotal=30.00",
                audit.get(audit.size() - 1).payload());

        RefundWriteResult r2 = fx.refundService.createRefund(new CreateRefundCommand(payment.id(), "ref-2", "90.50"));
        assertEquals(RefundStatus.SUCCEEDED, r2.refund().status());
        Payment afterSecond = fx.paymentService.getById(payment.id());
        assertEquals(PaymentStatus.REFUNDED, afterSecond.status());
        assertEquals("120.50", afterSecond.refundedAmount().toString());
        JsonNode p2 = JSON.readTree(fx.allOutboxEvents().get(fx.allOutboxEvents().size() - 1).payload());
        assertEquals("120.50", p2.get("refundedTotal").asString());

        BillingException over = assertThrows(BillingException.class,
                () -> fx.refundService.createRefund(new CreateRefundCommand(payment.id(), "ref-3", "0.01")));
        assertEquals(BillingException.Kind.UNPROCESSABLE, over.kind());
        assertEquals("PAYMENT_NOT_REFUNDABLE", over.code());
        assertEquals("REFUNDED", over.detail());
    }

    @Test
    @DisplayName("AC-24: refund gateway failure, rejections, retry success, and exhausted retries")
    void handlesRefundGatewayFailuresRejectionsAndRetries() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.createSampleOpenInvoice();
        Payment payment = fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();
        int outboxBefore = fx.allOutboxEvents().size();

        fx.enqueueRefundResults(new PaymentGateway.RefundResult.Failed("re_2"));
        RefundWriteResult failed = fx.refundService.createRefund(new CreateRefundCommand(payment.id(), "ref-fail", "30.00"));
        assertEquals(RefundStatus.FAILED, failed.refund().status());
        assertEquals("re_2", failed.refund().gatewayRefundId());
        assertEquals("FAILED", failed.refund().failureReason());
        assertEquals("0.00", fx.paymentService.getById(payment.id()).refundedAmount().toString());
        assertEquals(outboxBefore, fx.allOutboxEvents().size());

        for (int code : List.of(400, 409, 422)) {
            fx.refundRequests.clear();
            fx.enqueueRefundResults(new PaymentGateway.RefundResult.Rejected(code));
            RefundWriteResult rej = fx.refundService.createRefund(
                    new CreateRefundCommand(payment.id(), "ref-rej-" + code, "10.00"));
            assertEquals(1, fx.refundRequests.size());
            assertEquals(RefundStatus.FAILED, rej.refund().status());
            assertEquals("GATEWAY_REJECTED:" + code, rej.refund().failureReason());
        }

        fx.refundRequests.clear();
        fx.enqueueRefundResults(
                new PaymentGateway.RefundResult.TemporaryError(),
                new PaymentGateway.RefundResult.Succeeded("re_ok")
        );
        RefundWriteResult retried = fx.refundService.createRefund(new CreateRefundCommand(payment.id(), "ref-ok", "30.00"));
        assertEquals(2, fx.refundRequests.size());
        assertEquals(fx.refundRequests.get(0).refundId(), fx.refundRequests.get(1).refundId());
        assertEquals(RefundStatus.SUCCEEDED, retried.refund().status());

        fx.refundRequests.clear();
        fx.enqueueRefundResults(
                new PaymentGateway.RefundResult.TemporaryError(),
                new PaymentGateway.RefundResult.TemporaryError(),
                new PaymentGateway.RefundResult.TemporaryError()
        );
        RefundWriteResult pending = fx.refundService.createRefund(new CreateRefundCommand(payment.id(), "ref-pend", "10.00"));
        assertEquals(3, fx.refundRequests.size());
        assertEquals(RefundStatus.PENDING, pending.refund().status());
        assertEquals("30.00", fx.paymentService.getById(payment.id()).refundedAmount().toString());
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-25: refund idempotency replay matches normalized Money and rejects amount conflict")
    void enforcesRefundIdempotencyReplayAndAmountConflict() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.createSampleOpenInvoice();
        Payment payment = fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();

        RefundWriteResult first = fx.refundService.createRefund(new CreateRefundCommand(payment.id(), "ref-1", "30.00"));
        assertEquals(1, fx.refundRequests.size());

        RefundWriteResult replayExact = fx.refundService.createRefund(new CreateRefundCommand(payment.id(), "ref-1", "30.00"));
        assertTrue(replayExact.replayed());
        assertEquals(first.refund().id(), replayExact.refund().id());
        assertEquals(1, fx.refundRequests.size());

        RefundWriteResult replayNormalized = fx.refundService.createRefund(new CreateRefundCommand(payment.id(), "ref-1", "30"));
        assertTrue(replayNormalized.replayed());
        assertEquals(first.refund().id(), replayNormalized.refund().id());

        BillingException conflict = assertThrows(BillingException.class,
                () -> fx.refundService.createRefund(new CreateRefundCommand(payment.id(), "ref-1", "31.00")));
        assertEquals(BillingException.Kind.CONFLICT, conflict.kind());
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.code());
        assertEquals("ref-1", conflict.detail());

        fx.refundService.createRefund(new CreateRefundCommand(payment.id(), "ref-2", "90.50"));
        assertEquals(PaymentStatus.REFUNDED, fx.paymentService.getById(payment.id()).status());
        RefundWriteResult replayAfterFull = fx.refundService.createRefund(
                new CreateRefundCommand(payment.id(), "ref-1", "30.00"));
        assertTrue(replayAfterFull.replayed());
        assertEquals(first.refund().id(), replayAfterFull.refund().id());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-input-cost")
    @Tag("risk-money")
    @Tag("risk-state")
    @DisplayName("AC-26: validates refund inputs, bounds amount fast, and checks status and remaining balance")
    void validatesRefundInputsAndChecksStatusAndRemainingAmount() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Invoice invoice = fx.createSampleOpenInvoice();
        Payment succeeded = fx.paymentService.createPayment(new CreatePaymentCommand(invoice.id(), "pay-1")).payment();

        assertRefusal(() -> fx.refundService.createRefund(new CreateRefundCommand("bad id", null, null)),
                BillingException.Kind.INVALID, "VALIDATION", "paymentId");
        for (String badKey : new String[]{null, "", "   ", "k".repeat(65), "bad key"}) {
            assertRefusal(() -> fx.refundService.createRefund(new CreateRefundCommand(succeeded.id(), badKey, "bad")),
                    BillingException.Kind.INVALID, "VALIDATION", "idempotencyKey");
        }
        long startNanos = System.nanoTime();
        for (String badAmt : new String[]{null, "", "0.00", "-1.00", "30.001", "abc", "1E+20000000", "1000000000000.00"}) {
            assertRefusal(() -> fx.refundService.createRefund(new CreateRefundCommand(succeeded.id(), "ref-x", badAmt)),
                    BillingException.Kind.INVALID, "VALIDATION", "amount");
        }
        assertTrue(Duration.ofNanos(System.nanoTime() - startNanos).compareTo(Duration.ofSeconds(1)) < 0);

        assertRefusal(() -> fx.refundService.createRefund(new CreateRefundCommand("missing-pay", "ref-x", "0.01")),
                BillingException.Kind.NOT_FOUND, "NOT_FOUND", "missing-pay");

        Invoice invPend = fx.createSampleOpenInvoice();
        fx.enqueueChargeResults(new PaymentGateway.ChargeResult.Pending("ch_p"));
        Payment pending = fx.paymentService.createPayment(new CreatePaymentCommand(invPend.id(), "p1")).payment();
        assertRefusal(() -> fx.refundService.createRefund(new CreateRefundCommand(pending.id(), "r1", "10.00")),
                BillingException.Kind.UNPROCESSABLE, "PAYMENT_NOT_REFUNDABLE", "PENDING");

        Invoice invFail = fx.createSampleOpenInvoice();
        fx.enqueueChargeResults(new PaymentGateway.ChargeResult.Declined("ch_f", "err"));
        Payment failed = fx.paymentService.createPayment(new CreatePaymentCommand(invFail.id(), "p1")).payment();
        assertRefusal(() -> fx.refundService.createRefund(new CreateRefundCommand(failed.id(), "r1", "10.00")),
                BillingException.Kind.UNPROCESSABLE, "PAYMENT_NOT_REFUNDABLE", "FAILED");

        assertTrue(fx.refundRequests.isEmpty());

        fx.enqueueRefundResults(new PaymentGateway.RefundResult.Succeeded("re_1"));
        fx.refundService.createRefund(new CreateRefundCommand(succeeded.id(), "ref-1", "30.00"));
        fx.enqueueRefundResults(
                new PaymentGateway.RefundResult.TemporaryError(),
                new PaymentGateway.RefundResult.TemporaryError(),
                new PaymentGateway.RefundResult.TemporaryError()
        );
        fx.refundService.createRefund(new CreateRefundCommand(succeeded.id(), "ref-2", "50.00"));

        assertRefusal(() -> fx.refundService.createRefund(new CreateRefundCommand(succeeded.id(), "ref-3", "40.51")),
                BillingException.Kind.UNPROCESSABLE, "REFUND_EXCEEDS_PAYMENT", "40.50");

        fx.enqueueRefundResults(new PaymentGateway.RefundResult.Succeeded("re_3"));
        RefundWriteResult exact = fx.refundService.createRefund(new CreateRefundCommand(succeeded.id(), "ref-3", "40.50"));
        assertEquals(RefundStatus.SUCCEEDED, exact.refund().status());
        assertEquals("70.50", fx.paymentService.getById(succeeded.id()).refundedAmount().toString());
    }

    private static void assertRefusal(Runnable call, BillingException.Kind kind, String code, String detail) {
        BillingException ex = assertThrows(BillingException.class, call::run);
        assertEquals(kind, ex.kind());
        assertEquals(code, ex.code());
        assertEquals(detail, ex.detail());
    }
}
