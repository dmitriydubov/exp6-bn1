package com.example.billing.application;

import com.example.billing.domain.Invoice;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentGatewayEvent;
import com.example.billing.domain.PaymentPolicy;
import com.example.billing.domain.PaymentStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.transaction.annotation.Transactional;

/**
 * Validates, deduplicates, and atomically applies signed payment gateway webhook events.
 */
public class WebhookService {

    private static final String TYPE_SUCCEEDED = "charge.succeeded";
    private static final String TYPE_DECLINED = "charge.declined";
    private static final int MAX_DECLINE_CODE_LENGTH = 200;

    private final PaymentGatewayEventRepository gatewayEvents;
    private final InvoiceRepository invoices;
    private final PaymentRepository payments;
    private final PaymentTransactionService paymentTx;
    private final Clock clock;

    public WebhookService(
            PaymentGatewayEventRepository gatewayEvents,
            InvoiceRepository invoices,
            PaymentRepository payments,
            PaymentTransactionService paymentTx,
            Clock clock
    ) {
        this.gatewayEvents = gatewayEvents;
        this.invoices = invoices;
        this.payments = payments;
        this.paymentTx = paymentTx;
        this.clock = clock;
    }

    @Transactional
    public WebhookProcessResult processEvent(WebhookEventCommand cmd) {
        String eventId = InputValidator.requireText(cmd.eventId(), "eventId");
        String type = requireEventType(cmd.type());
        String chargeId = InputValidator.requireText(cmd.chargeId(), "chargeId");
        String merchantReference = InputValidator.requireText(cmd.merchantReference(), "merchantReference");
        Instant occurredAt = ScalarValidator.requireInstant(cmd.occurredAt(), "occurredAt");
        String declineCode = parseOptionalDeclineCode(cmd.declineCode());

        Instant now = clock.instant();
        PaymentGatewayEvent gatewayEvent = new PaymentGatewayEvent(
                eventId,
                type,
                merchantReference,
                chargeId,
                occurredAt,
                now
        );
        if (!gatewayEvents.insertIfAbsent(gatewayEvent)) {
            return new WebhookProcessResult(eventId, WebhookOutcome.DUPLICATE);
        }
        Optional<Payment> lookup = payments.findById(merchantReference);
        if (lookup.isEmpty()) {
            return new WebhookProcessResult(eventId, WebhookOutcome.UNKNOWN_PAYMENT);
        }
        Invoice invoice = invoices.findByIdForUpdate(lookup.get().invoiceId())
                .orElseThrow(() -> BillingException.notFound(lookup.get().invoiceId()));
        Payment current = payments.findByIdForUpdate(merchantReference)
                .orElseThrow(() -> BillingException.notFound(merchantReference));
        if (current.status() != PaymentStatus.PENDING) {
            return new WebhookProcessResult(eventId, WebhookOutcome.ALREADY_FINAL);
        }
        boolean applied = TYPE_SUCCEEDED.equals(type)
                ? paymentTx.completeSucceeded(invoice, current, chargeId, current.attempts(), occurredAt, now).isPresent()
                : paymentTx.completeFailed(
                        current,
                        chargeId,
                        PaymentPolicy.declineReason(declineCode),
                        current.attempts(),
                        now
                ).isPresent();
        return new WebhookProcessResult(eventId, applied ? WebhookOutcome.APPLIED : WebhookOutcome.ALREADY_FINAL);
    }

    private static String requireEventType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw BillingException.invalid("type");
        }
        String trimmed = raw.trim();
        if (!TYPE_SUCCEEDED.equals(trimmed) && !TYPE_DECLINED.equals(trimmed)) {
            throw BillingException.invalid("type");
        }
        return trimmed;
    }

    private static String parseOptionalDeclineCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_DECLINE_CODE_LENGTH) {
            throw BillingException.invalid("declineCode");
        }
        return trimmed;
    }
}
