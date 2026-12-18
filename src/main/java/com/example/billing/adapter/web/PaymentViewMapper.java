package com.example.billing.adapter.web;

import com.example.billing.adapter.web.PaymentViews.PaymentView;
import com.example.billing.adapter.web.PaymentViews.ReconcileView;
import com.example.billing.adapter.web.PaymentViews.RefundView;
import com.example.billing.adapter.web.PaymentViews.WebhookView;
import com.example.billing.application.ReconciliationReport;
import com.example.billing.application.WebhookProcessResult;
import com.example.billing.domain.Payment;
import com.example.billing.domain.Refund;

/**
 * Maps payment, refund, webhook, and reconciliation domain objects to HTTP views.
 */
public final class PaymentViewMapper {

    private PaymentViewMapper() {
    }

    public static PaymentView toPaymentView(Payment payment, boolean replayed) {
        return new PaymentView(
                payment.id(),
                payment.invoiceId(),
                payment.accountId(),
                payment.amount().toString(),
                payment.refundedAmount().toString(),
                payment.status().name(),
                payment.chargeId(),
                payment.failureReason(),
                payment.attempts(),
                payment.createdAt().toString(),
                payment.updatedAt().toString(),
                replayed
        );
    }

    public static RefundView toRefundView(Refund refund, boolean replayed) {
        return new RefundView(
                refund.id(),
                refund.paymentId(),
                refund.amount().toString(),
                refund.status().name(),
                refund.gatewayRefundId(),
                refund.failureReason(),
                refund.createdAt().toString(),
                refund.updatedAt().toString(),
                replayed
        );
    }

    public static WebhookView toWebhookView(WebhookProcessResult result) {
        return new WebhookView(result.eventId(), result.outcome().name());
    }

    public static ReconcileView toReconcileView(ReconciliationReport report) {
        return new ReconcileView(
                report.checked(),
                report.succeeded(),
                report.failed(),
                report.stillPending()
        );
    }
}
