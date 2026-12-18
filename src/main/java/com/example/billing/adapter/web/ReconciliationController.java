package com.example.billing.adapter.web;

import com.example.billing.adapter.web.PaymentViews.ReconcileView;
import com.example.billing.application.ReconciliationService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP endpoint for triggering stuck payment and refund reconciliation on demand.
 */
@RestController
public class ReconciliationController {

    private final ReconciliationService reconciliation;

    public ReconciliationController(ReconciliationService reconciliation) {
        this.reconciliation = reconciliation;
    }

    @PostMapping("/api/payments/reconcile")
    public ReconcileView reconcile() {
        return PaymentViewMapper.toReconcileView(reconciliation.reconcile());
    }
}
