package com.example.billing.application;

public record WebhookProcessResult(String eventId, WebhookOutcome outcome) {
}
