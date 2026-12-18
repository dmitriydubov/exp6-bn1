package com.example.billing.application;

public record CreateRefundCommand(String paymentId, String idempotencyKey, String amount) {
}
