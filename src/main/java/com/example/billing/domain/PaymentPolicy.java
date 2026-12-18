package com.example.billing.domain;

import java.time.Instant;

/**
 * Pure state transitions and monetary calculations for payments and partial refunds.
 */
public final class PaymentPolicy {

    private PaymentPolicy() {
    }

    public static Payment newPendingPayment(String id, Invoice invoice, String idempotencyKey, Instant now) {
        return new Payment(
                id,
                invoice.id(),
                invoice.accountId(),
                idempotencyKey,
                invoice.total(),
                Money.ZERO,
                PaymentStatus.PENDING,
                null,
                null,
                0,
                now,
                now
        );
    }

    public static Payment markPaymentSucceeded(Payment payment, String chargeId, int attempts, Instant now) {
        return new Payment(
                payment.id(),
                payment.invoiceId(),
                payment.accountId(),
                payment.idempotencyKey(),
                payment.amount(),
                payment.refundedAmount(),
                PaymentStatus.SUCCEEDED,
                chargeId,
                null,
                attempts,
                payment.createdAt(),
                now
        );
    }

    public static Payment markPaymentFailed(
            Payment payment,
            String chargeId,
            String failureReason,
            int attempts,
            Instant now
    ) {
        return new Payment(
                payment.id(),
                payment.invoiceId(),
                payment.accountId(),
                payment.idempotencyKey(),
                payment.amount(),
                payment.refundedAmount(),
                PaymentStatus.FAILED,
                chargeId,
                failureReason,
                attempts,
                payment.createdAt(),
                now
        );
    }

    public static Payment markPaymentPendingProgress(Payment payment, String chargeId, int attempts, Instant now) {
        return new Payment(
                payment.id(),
                payment.invoiceId(),
                payment.accountId(),
                payment.idempotencyKey(),
                payment.amount(),
                payment.refundedAmount(),
                PaymentStatus.PENDING,
                chargeId,
                null,
                attempts,
                payment.createdAt(),
                now
        );
    }

    public static String declineReason(String declineCode) {
        return "DECLINED:" + (declineCode == null ? "" : declineCode);
    }

    public static String gatewayRejectedReason(int httpStatus) {
        return "GATEWAY_REJECTED:" + httpStatus;
    }

    public static boolean isRefundable(PaymentStatus status) {
        return status == PaymentStatus.SUCCEEDED || status == PaymentStatus.PARTIALLY_REFUNDED;
    }

    public static Money remainingRefundable(Payment payment, Money pendingRefundsTotal) {
        return payment.amount().subtract(payment.refundedAmount()).subtract(pendingRefundsTotal);
    }

    public static Payment applyRefund(Payment payment, Money refundAmount, Instant now) {
        Money nextRefunded = payment.refundedAmount().add(refundAmount);
        PaymentStatus nextStatus = nextRefunded.compareTo(payment.amount()) >= 0
                ? PaymentStatus.REFUNDED
                : PaymentStatus.PARTIALLY_REFUNDED;
        return new Payment(
                payment.id(),
                payment.invoiceId(),
                payment.accountId(),
                payment.idempotencyKey(),
                payment.amount(),
                nextRefunded,
                nextStatus,
                payment.chargeId(),
                payment.failureReason(),
                payment.attempts(),
                payment.createdAt(),
                now
        );
    }

    public static Refund newPendingRefund(
            String id,
            String paymentId,
            String idempotencyKey,
            Money amount,
            Instant now
    ) {
        return new Refund(id, paymentId, idempotencyKey, amount, RefundStatus.PENDING, null, null, now, now);
    }

    public static Refund markRefundSucceeded(Refund refund, String gatewayRefundId, Instant now) {
        return new Refund(
                refund.id(),
                refund.paymentId(),
                refund.idempotencyKey(),
                refund.amount(),
                RefundStatus.SUCCEEDED,
                gatewayRefundId,
                null,
                refund.createdAt(),
                now
        );
    }

    public static Refund markRefundFailed(
            Refund refund,
            String gatewayRefundId,
            String failureReason,
            Instant now
    ) {
        return new Refund(
                refund.id(),
                refund.paymentId(),
                refund.idempotencyKey(),
                refund.amount(),
                RefundStatus.FAILED,
                gatewayRefundId,
                failureReason,
                refund.createdAt(),
                now
        );
    }
}
