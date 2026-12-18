package com.example.billing.application;

import com.example.billing.domain.Money;
import com.example.billing.domain.Refund;
import java.time.Duration;
import java.util.List;

/**
 * Orchestrates partial payment refunds through the external gateway outside database transactions.
 */
public class RefundService {

    private final RefundTransactionService tx;
    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final PaymentGateway gateway;
    private final BackoffSleeper sleeper;
    private final RetrySettings retrySettings;

    public RefundService(
            RefundTransactionService tx,
            PaymentRepository payments,
            RefundRepository refunds,
            PaymentGateway gateway,
            BackoffSleeper sleeper,
            RetrySettings retrySettings
    ) {
        this.tx = tx;
        this.payments = payments;
        this.refunds = refunds;
        this.gateway = gateway;
        this.sleeper = sleeper;
        this.retrySettings = retrySettings;
    }

    public RefundWriteResult createRefund(CreateRefundCommand cmd) {
        String paymentId = InputValidator.requireKey(cmd.paymentId(), "paymentId");
        String idempotencyKey = InputValidator.requireKey(cmd.idempotencyKey(), "idempotencyKey");
        Money amount = ScalarValidator.requireRefundAmount(cmd.amount(), "amount");
        RefundTransactionService.RefundInitiation initiated = tx.initiateRefund(paymentId, idempotencyKey, amount);
        if (initiated.replayed()) {
            return new RefundWriteResult(initiated.refund(), true);
        }
        Refund pending = initiated.refund();
        PaymentGateway.RefundResult outcome = executeRefundWithRetries(pending, initiated.chargeId());
        Refund updated = tx.recordRefundOutcome(pending.paymentId(), pending.id(), outcome);
        return new RefundWriteResult(updated, false);
    }

    public List<Refund> listByPayment(String rawPaymentId) {
        String paymentId = InputValidator.requireKey(rawPaymentId, "paymentId");
        payments.findById(paymentId).orElseThrow(() -> BillingException.notFound(paymentId));
        return refunds.findByPayment(paymentId);
    }

    private PaymentGateway.RefundResult executeRefundWithRetries(Refund refund, String chargeId) {
        PaymentGateway.RefundRequest request = new PaymentGateway.RefundRequest(
                refund.id(),
                chargeId,
                refund.amount()
        );
        int maxAttempts = Math.max(1, retrySettings.maxAttempts());
        Duration backoff = retrySettings.initialBackoff();
        PaymentGateway.RefundResult lastResult = new PaymentGateway.RefundResult.TemporaryError();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            lastResult = gateway.createRefund(request);
            if (!(lastResult instanceof PaymentGateway.RefundResult.TemporaryError)) {
                break;
            }
            if (attempt < maxAttempts) {
                try {
                    sleeper.sleep(backoff);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
                backoff = backoff.multipliedBy(2);
            }
        }
        return lastResult;
    }
}
