package com.example.billing.application;

public record WebhookEventCommand(
        String eventId,
        String type,
        String chargeId,
        String merchantReference,
        String occurredAt,
        String declineCode
) {
}
