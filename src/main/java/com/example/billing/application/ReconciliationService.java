package com.example.billing.application;

import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentPolicy;
import com.example.billing.domain.Refund;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Reconciles stuck PENDING payments and refunds against the gateway outside database transactions.
 */
public class ReconciliationService {

    private static final int BATCH_LIMIT = 100;

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final PaymentGateway gateway;
    private final PaymentTransactionService paymentTx;
    private final RefundTransactionService refundTx;
    private final ReconcileSettings settings;
    private final Clock clock;

    public ReconciliationService(
            PaymentRepository payments,
            RefundRepository refunds,
            PaymentGateway gateway,
            PaymentTransactionService paymentTx,
            RefundTransactionService refundTx,
            ReconcileSettings settings,
            Clock clock
    ) {
        this.payments = payments;
        this.refunds = refunds;
        this.gateway = gateway;
        this.paymentTx = paymentTx;
        this.refundTx = refundTx;
        this.settings = settings;
        this.clock = clock;
    }

    public ReconciliationReport reconcile() {
        Instant cutoff = clock.instant().minus(settings.stuckAfter());
        Counters counters = new Counters();
        reconcilePayments(cutoff, counters);
        reconcileRefunds(cutoff, counters);
        return new ReconciliationReport(
                counters.checked,
                counters.succeeded,
                counters.failed,
                counters.stillPending
        );
    }

    private void reconcilePayments(Instant cutoff, Counters counters) {
        List<Payment> stuck = payments.findStuckPending(cutoff, BATCH_LIMIT);
        for (Payment payment : stuck) {
            counters.checked++;
            PaymentGateway.ChargeLookupResult lookup = gateway.getChargeByMerchantReference(payment.id());
            switch (lookup) {
                case PaymentGateway.ChargeLookupResult.Succeeded s ->
                        recordOutcome(counters, paymentTx.reconcileChargeSucceeded(
                                payment.invoiceId(), payment.id(), s.chargeId()));
                case PaymentGateway.ChargeLookupResult.Declined d ->
                        recordOutcome(counters, paymentTx.reconcileChargeFailed(
                                payment.invoiceId(),
                                payment.id(),
                                d.chargeId(),
                                PaymentPolicy.declineReason(d.declineCode())));
                case PaymentGateway.ChargeLookupResult.NotFound ignored ->
                        recordOutcome(counters, paymentTx.reconcileChargeFailed(
                                payment.invoiceId(), payment.id(), payment.chargeId(), "NOT_CHARGED"));
                case PaymentGateway.ChargeLookupResult.Pending ignored -> counters.stillPending++;
                case PaymentGateway.ChargeLookupResult.TemporaryError ignored -> counters.stillPending++;
            }
        }
    }

    private void reconcileRefunds(Instant cutoff, Counters counters) {
        List<Refund> stuck = refunds.findStuckPending(cutoff, BATCH_LIMIT);
        for (Refund refund : stuck) {
            counters.checked++;
            PaymentGateway.RefundLookupResult lookup = gateway.getRefundByMerchantReference(refund.id());
            switch (lookup) {
                case PaymentGateway.RefundLookupResult.Succeeded s ->
                        recordOutcome(counters, refundTx.reconcileRefundSucceeded(
                                refund.paymentId(), refund.id(), s.refundId()));
                case PaymentGateway.RefundLookupResult.Failed f ->
                        recordOutcome(counters, refundTx.reconcileRefundFailed(
                                refund.paymentId(), refund.id(), f.refundId(), "FAILED"));
                case PaymentGateway.RefundLookupResult.NotFound ignored ->
                        recordOutcome(counters, refundTx.reconcileRefundFailed(
                                refund.paymentId(), refund.id(), refund.gatewayRefundId(), "NOT_REFUNDED"));
                case PaymentGateway.RefundLookupResult.TemporaryError ignored -> counters.stillPending++;
            }
        }
    }

    private static void recordOutcome(Counters counters, TransitionOutcome outcome) {
        switch (outcome) {
            case TRANSITIONED_SUCCEEDED -> counters.succeeded++;
            case TRANSITIONED_FAILED -> counters.failed++;
            case ALREADY_FINAL -> {
            }
        }
    }

    private static final class Counters {
        int checked;
        int succeeded;
        int failed;
        int stillPending;
    }
}
