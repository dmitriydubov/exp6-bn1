package com.example.billing.application;

import com.example.billing.domain.Payment;
import java.time.Duration;
import java.util.List;

/**
 * Orchestrates invoice payments through the external gateway outside database transactions.
 */
public class PaymentService {

    private final PaymentTransactionService tx;
    private final PaymentRepository payments;
    private final InvoiceRepository invoices;
    private final PaymentGateway gateway;
    private final BackoffSleeper sleeper;
    private final RetrySettings retrySettings;

    public PaymentService(
            PaymentTransactionService tx,
            PaymentRepository payments,
            InvoiceRepository invoices,
            PaymentGateway gateway,
            BackoffSleeper sleeper,
            RetrySettings retrySettings
    ) {
        this.tx = tx;
        this.payments = payments;
        this.invoices = invoices;
        this.gateway = gateway;
        this.sleeper = sleeper;
        this.retrySettings = retrySettings;
    }

    public PaymentWriteResult createPayment(CreatePaymentCommand cmd) {
        String invoiceId = InputValidator.requireKey(cmd.invoiceId(), "invoiceId");
        String idempotencyKey = InputValidator.requireKey(cmd.idempotencyKey(), "idempotencyKey");
        PaymentWriteResult initiated = tx.initiatePayment(invoiceId, idempotencyKey);
        if (initiated.replayed()) {
            return initiated;
        }
        Payment pending = initiated.payment();
        ChargeExecution execution = executeChargeWithRetries(pending);
        Payment updated = tx.recordChargeOutcome(
                pending.invoiceId(),
                pending.id(),
                execution.result(),
                execution.attempts()
        );
        return new PaymentWriteResult(updated, false);
    }

    public Payment getById(String rawPaymentId) {
        String paymentId = InputValidator.requireKey(rawPaymentId, "paymentId");
        return payments.findById(paymentId).orElseThrow(() -> BillingException.notFound(paymentId));
    }

    public List<Payment> listByInvoice(String rawInvoiceId) {
        String invoiceId = InputValidator.requireKey(rawInvoiceId, "invoiceId");
        invoices.findById(invoiceId).orElseThrow(() -> BillingException.notFound(invoiceId));
        return payments.findByInvoice(invoiceId);
    }

    private ChargeExecution executeChargeWithRetries(Payment payment) {
        PaymentGateway.ChargeRequest request = new PaymentGateway.ChargeRequest(
                payment.id(),
                payment.amount(),
                payment.invoiceId()
        );
        int maxAttempts = Math.max(1, retrySettings.maxAttempts());
        Duration backoff = retrySettings.initialBackoff();
        int attempts = 0;
        PaymentGateway.ChargeResult lastResult = new PaymentGateway.ChargeResult.TemporaryError();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            attempts = attempt;
            lastResult = gateway.createCharge(request);
            if (!(lastResult instanceof PaymentGateway.ChargeResult.TemporaryError)) {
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
        return new ChargeExecution(lastResult, attempts);
    }

    private record ChargeExecution(PaymentGateway.ChargeResult result, int attempts) {
    }
}
