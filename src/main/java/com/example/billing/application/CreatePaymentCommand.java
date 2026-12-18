package com.example.billing.application;

public record CreatePaymentCommand(String invoiceId, String idempotencyKey) {
}
