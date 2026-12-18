package com.example.billing.adapter.scheduling;

import com.example.billing.application.ReconciliationService;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Periodically reconciles stuck pending payments and refunds.
 */
public class ReconciliationScheduler {

    private final ReconciliationService reconciliationService;

    public ReconciliationScheduler(ReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @Scheduled(
            fixedDelayString = "${billing.payments.reconcile-interval}",
            initialDelayString = "${billing.payments.reconcile-interval}"
    )
    public void reconcileStuckOperations() {
        reconciliationService.reconcile();
    }
}
