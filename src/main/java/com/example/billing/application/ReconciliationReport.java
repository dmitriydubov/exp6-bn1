package com.example.billing.application;

public record ReconciliationReport(int checked, int succeeded, int failed, int stillPending) {
}
