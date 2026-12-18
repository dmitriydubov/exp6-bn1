package com.example.billing.application;

import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentPolicy;
import com.example.billing.domain.PaymentStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional persistence steps for payment creation and finalization, separate from gateway orchestration.
 */
public class PaymentTransactionService {

    private static final String AGGREGATE_INVOICE = "INVOICE";
    private static final String AGGREGATE_PAYMENT = "PAYMENT";

    private final InvoiceRepository invoices;
    private final PaymentRepository payments;
    private final OutboxEventRepository outbox;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;

    public PaymentTransactionService(
            InvoiceRepository invoices,
            PaymentRepository payments,
            OutboxEventRepository outbox,
            AuditService audit,
            IdGenerator ids,
            Clock clock
    ) {
        this.invoices = invoices;
        this.payments = payments;
        this.outbox = outbox;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
    }

    @Transactional
    public PaymentWriteResult initiatePayment(String invoiceId, String idempotencyKey) {
        Invoice invoice = invoices.findByIdForUpdate(invoiceId)
                .orElseThrow(() -> BillingException.notFound(invoiceId));
        Optional<Payment> existing = payments.findByIdempotencyKey(invoice.id(), idempotencyKey);
        if (existing.isPresent()) {
            return new PaymentWriteResult(existing.get(), true);
        }
        if (invoice.status() != InvoiceStatus.OPEN) {
            throw BillingException.unprocessable("INVOICE_NOT_OPEN", invoice.status().name());
        }
        Optional<Payment> pending = payments.findPendingByInvoice(invoice.id());
        if (pending.isPresent()) {
            throw BillingException.conflict("PAYMENT_IN_PROGRESS", pending.get().id());
        }
        Payment candidate = PaymentPolicy.newPendingPayment(ids.nextId(), invoice, idempotencyKey, clock.instant());
        if (!payments.insertIfAbsent(candidate)) {
            Payment raced = payments.findByIdempotencyKey(invoice.id(), idempotencyKey)
                    .orElseThrow(() -> BillingException.conflict("IDEMPOTENCY_CONFLICT", idempotencyKey));
            return new PaymentWriteResult(raced, true);
        }
        return new PaymentWriteResult(candidate, false);
    }

    @Transactional
    public Payment recordChargeOutcome(
            String invoiceId,
            String paymentId,
            PaymentGateway.ChargeResult outcome,
            int attempts
    ) {
        Invoice invoice = invoices.findByIdForUpdate(invoiceId)
                .orElseThrow(() -> BillingException.notFound(invoiceId));
        Payment current = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> BillingException.notFound(paymentId));
        if (current.status() != PaymentStatus.PENDING) {
            return current;
        }
        Instant now = clock.instant();
        return switch (outcome) {
            case PaymentGateway.ChargeResult.Succeeded s ->
                    completeSucceeded(invoice, current, s.chargeId(), attempts, now, now)
                            .orElseGet(() -> payments.findById(current.id()).orElse(current));
            case PaymentGateway.ChargeResult.Declined d ->
                    completeFailed(current, d.chargeId(), PaymentPolicy.declineReason(d.declineCode()), attempts, now)
                            .orElseGet(() -> payments.findById(current.id()).orElse(current));
            case PaymentGateway.ChargeResult.Rejected r ->
                    completeFailed(current, null, PaymentPolicy.gatewayRejectedReason(r.httpStatus()), attempts, now)
                            .orElseGet(() -> payments.findById(current.id()).orElse(current));
            case PaymentGateway.ChargeResult.Pending p ->
                    updatePending(current, p.chargeId(), attempts, now);
            case PaymentGateway.ChargeResult.TemporaryError ignored ->
                    updatePending(current, current.chargeId(), attempts, now);
        };
    }

    @Transactional
    public TransitionOutcome reconcileChargeSucceeded(String invoiceId, String paymentId, String chargeId) {
        Invoice invoice = invoices.findByIdForUpdate(invoiceId)
                .orElseThrow(() -> BillingException.notFound(invoiceId));
        Payment current = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> BillingException.notFound(paymentId));
        if (current.status() != PaymentStatus.PENDING) {
            return TransitionOutcome.ALREADY_FINAL;
        }
        Instant now = clock.instant();
        return completeSucceeded(invoice, current, chargeId, current.attempts(), now, now).isPresent()
                ? TransitionOutcome.TRANSITIONED_SUCCEEDED
                : TransitionOutcome.ALREADY_FINAL;
    }

    @Transactional
    public TransitionOutcome reconcileChargeFailed(
            String invoiceId,
            String paymentId,
            String chargeId,
            String reason
    ) {
        invoices.findByIdForUpdate(invoiceId)
                .orElseThrow(() -> BillingException.notFound(invoiceId));
        Payment current = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> BillingException.notFound(paymentId));
        if (current.status() != PaymentStatus.PENDING) {
            return TransitionOutcome.ALREADY_FINAL;
        }
        return completeFailed(current, chargeId, reason, current.attempts(), clock.instant()).isPresent()
                ? TransitionOutcome.TRANSITIONED_FAILED
                : TransitionOutcome.ALREADY_FINAL;
    }

    @Transactional
    public Optional<Payment> completeSucceeded(
            Invoice invoice,
            Payment current,
            String chargeId,
            int attempts,
            Instant paidAt,
            Instant now
    ) {
        Payment updated = PaymentPolicy.markPaymentSucceeded(current, chargeId, attempts, now);
        if (!payments.updateFromPending(updated)) {
            return Optional.empty();
        }
        if (!invoices.updateStatusIfStatus(invoice.id(), InvoiceStatus.OPEN, InvoiceStatus.PAID, paidAt)) {
            throw BillingException.conflict("CONCURRENT_MODIFICATION", invoice.id());
        }
        OutboxEvent event = new OutboxEvent(
                ids.nextId(),
                0L,
                AGGREGATE_INVOICE,
                invoice.id(),
                "INVOICE_PAID",
                OutboxPayloadCodec.invoicePaid(invoice, updated.id(), paidAt),
                now,
                null
        );
        outbox.insert(event);
        audit.append(
                AGGREGATE_PAYMENT,
                updated.id(),
                "PAYMENT_SUCCEEDED",
                "invoiceId=" + invoice.id() + ",amount=" + updated.amount() + ",chargeId=" + chargeId
        );
        audit.append(AGGREGATE_INVOICE, invoice.id(), "INVOICE_PAID", "total=" + invoice.total());
        return Optional.of(updated);
    }

    @Transactional
    public Optional<Payment> completeFailed(
            Payment current,
            String chargeId,
            String reason,
            int attempts,
            Instant now
    ) {
        Payment updated = PaymentPolicy.markPaymentFailed(current, chargeId, reason, attempts, now);
        if (!payments.updateFromPending(updated)) {
            return Optional.empty();
        }
        OutboxEvent event = new OutboxEvent(
                ids.nextId(),
                0L,
                AGGREGATE_PAYMENT,
                updated.id(),
                "PAYMENT_FAILED",
                OutboxPayloadCodec.paymentFailed(updated.id(), updated.invoiceId(), reason),
                now,
                null
        );
        outbox.insert(event);
        return Optional.of(updated);
    }

    private Payment updatePending(Payment current, String chargeId, int attempts, Instant now) {
        Payment updated = PaymentPolicy.markPaymentPendingProgress(current, chargeId, attempts, now);
        if (!payments.updateFromPending(updated)) {
            return payments.findById(current.id()).orElse(current);
        }
        return updated;
    }
}
