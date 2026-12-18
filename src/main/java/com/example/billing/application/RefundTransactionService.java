package com.example.billing.application;

import com.example.billing.domain.Money;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentPolicy;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional persistence steps for refund creation and finalization, separate from gateway orchestration.
 */
public class RefundTransactionService {

    private static final String AGGREGATE_PAYMENT = "PAYMENT";

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final OutboxEventRepository outbox;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;

    public record RefundInitiation(Refund refund, String chargeId, boolean replayed) {
    }

    public RefundTransactionService(
            PaymentRepository payments,
            RefundRepository refunds,
            OutboxEventRepository outbox,
            AuditService audit,
            IdGenerator ids,
            Clock clock
    ) {
        this.payments = payments;
        this.refunds = refunds;
        this.outbox = outbox;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
    }

    @Transactional
    public RefundInitiation initiateRefund(String paymentId, String idempotencyKey, Money amount) {
        Payment payment = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> BillingException.notFound(paymentId));
        Optional<Refund> existing = refunds.findByIdempotencyKey(payment.id(), idempotencyKey);
        if (existing.isPresent()) {
            return verifyReplay(existing.get(), payment.chargeId(), amount);
        }
        if (!PaymentPolicy.isRefundable(payment.status())) {
            throw BillingException.unprocessable("PAYMENT_NOT_REFUNDABLE", payment.status().name());
        }
        Money pendingTotal = refunds.sumPendingAmountByPayment(payment.id());
        Money remaining = PaymentPolicy.remainingRefundable(payment, pendingTotal);
        if (amount.compareTo(remaining) > 0) {
            throw BillingException.unprocessable("REFUND_EXCEEDS_PAYMENT", remaining.toString());
        }
        Refund candidate = PaymentPolicy.newPendingRefund(ids.nextId(), payment.id(), idempotencyKey, amount, clock.instant());
        if (!refunds.insertIfAbsent(candidate)) {
            Refund raced = refunds.findByIdempotencyKey(payment.id(), idempotencyKey)
                    .orElseThrow(() -> BillingException.conflict("IDEMPOTENCY_CONFLICT", idempotencyKey));
            return verifyReplay(raced, payment.chargeId(), amount);
        }
        return new RefundInitiation(candidate, payment.chargeId(), false);
    }

    @Transactional
    public Refund recordRefundOutcome(String paymentId, String refundId, PaymentGateway.RefundResult outcome) {
        if (outcome instanceof PaymentGateway.RefundResult.TemporaryError) {
            return refunds.findById(refundId).orElseThrow(() -> BillingException.notFound(refundId));
        }
        Payment payment = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> BillingException.notFound(paymentId));
        Refund current = refunds.findByIdForUpdate(refundId)
                .orElseThrow(() -> BillingException.notFound(refundId));
        if (current.status() != RefundStatus.PENDING) {
            return current;
        }
        Instant now = clock.instant();
        return switch (outcome) {
            case PaymentGateway.RefundResult.Succeeded s ->
                    completeSucceeded(payment, current, s.refundId(), now)
                            .orElseGet(() -> refunds.findById(current.id()).orElse(current));
            case PaymentGateway.RefundResult.Failed f ->
                    completeFailed(current, f.refundId(), "FAILED", now)
                            .orElseGet(() -> refunds.findById(current.id()).orElse(current));
            case PaymentGateway.RefundResult.Rejected r ->
                    completeFailed(current, null, PaymentPolicy.gatewayRejectedReason(r.httpStatus()), now)
                            .orElseGet(() -> refunds.findById(current.id()).orElse(current));
            case PaymentGateway.RefundResult.TemporaryError ignored -> current;
        };
    }

    private static RefundInitiation verifyReplay(Refund existing, String chargeId, Money amount) {
        if (!existing.amount().equals(amount)) {
            throw BillingException.conflict("IDEMPOTENCY_CONFLICT", existing.idempotencyKey());
        }
        return new RefundInitiation(existing, chargeId, true);
    }

    @Transactional
    public TransitionOutcome reconcileRefundSucceeded(String paymentId, String refundId, String gatewayRefundId) {
        Payment payment = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> BillingException.notFound(paymentId));
        Refund current = refunds.findByIdForUpdate(refundId)
                .orElseThrow(() -> BillingException.notFound(refundId));
        if (current.status() != RefundStatus.PENDING) {
            return TransitionOutcome.ALREADY_FINAL;
        }
        return completeSucceeded(payment, current, gatewayRefundId, clock.instant()).isPresent()
                ? TransitionOutcome.TRANSITIONED_SUCCEEDED
                : TransitionOutcome.ALREADY_FINAL;
    }

    @Transactional
    public TransitionOutcome reconcileRefundFailed(
            String paymentId,
            String refundId,
            String gatewayRefundId,
            String reason
    ) {
        payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> BillingException.notFound(paymentId));
        Refund current = refunds.findByIdForUpdate(refundId)
                .orElseThrow(() -> BillingException.notFound(refundId));
        if (current.status() != RefundStatus.PENDING) {
            return TransitionOutcome.ALREADY_FINAL;
        }
        return completeFailed(current, gatewayRefundId, reason, clock.instant()).isPresent()
                ? TransitionOutcome.TRANSITIONED_FAILED
                : TransitionOutcome.ALREADY_FINAL;
    }

    private Optional<Refund> completeSucceeded(
            Payment payment,
            Refund current,
            String gatewayRefundId,
            Instant now
    ) {
        Refund updatedRefund = PaymentPolicy.markRefundSucceeded(current, gatewayRefundId, now);
        if (!refunds.updateFromPending(updatedRefund)) {
            return Optional.empty();
        }
        Payment updatedPayment = PaymentPolicy.applyRefund(payment, updatedRefund.amount(), now);
        payments.updateRefunded(updatedPayment.id(), updatedPayment.refundedAmount(), updatedPayment.status(), now);
        OutboxEvent event = new OutboxEvent(
                ids.nextId(),
                0L,
                AGGREGATE_PAYMENT,
                payment.id(),
                "PAYMENT_REFUNDED",
                OutboxPayloadCodec.paymentRefunded(
                        payment.id(),
                        updatedRefund.id(),
                        updatedRefund.amount(),
                        updatedPayment.refundedAmount()
                ),
                now,
                null
        );
        outbox.insert(event);
        audit.append(
                AGGREGATE_PAYMENT,
                payment.id(),
                "PAYMENT_REFUNDED",
                "refundId=" + updatedRefund.id()
                        + ",amount=" + updatedRefund.amount()
                        + ",refundedTotal=" + updatedPayment.refundedAmount()
        );
        return Optional.of(updatedRefund);
    }

    private Optional<Refund> completeFailed(
            Refund current,
            String gatewayRefundId,
            String reason,
            Instant now
    ) {
        Refund updatedRefund = PaymentPolicy.markRefundFailed(current, gatewayRefundId, reason, now);
        if (!refunds.updateFromPending(updatedRefund)) {
            return Optional.empty();
        }
        return Optional.of(updatedRefund);
    }
}
