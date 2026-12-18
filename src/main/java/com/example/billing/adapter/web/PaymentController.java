package com.example.billing.adapter.web;

import com.example.billing.adapter.web.PaymentViews.CreatePaymentRequest;
import com.example.billing.adapter.web.PaymentViews.PaymentView;
import com.example.billing.application.CreatePaymentCommand;
import com.example.billing.application.PaymentService;
import com.example.billing.application.PaymentWriteResult;
import com.example.billing.domain.PaymentStatus;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP endpoints for creating and reading invoice payments.
 */
@RestController
public class PaymentController {

    private final PaymentService payments;

    public PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    @PostMapping("/api/invoices/{invoiceId}/payments")
    public ResponseEntity<PaymentView> create(
            @PathVariable("invoiceId") String invoiceId,
            @RequestBody CreatePaymentRequest request
    ) {
        PaymentWriteResult result = payments.createPayment(
                new CreatePaymentCommand(invoiceId, request.idempotencyKey())
        );
        HttpStatus status = resolveStatus(result);
        return ResponseEntity.status(status)
                .body(PaymentViewMapper.toPaymentView(result.payment(), result.replayed()));
    }

    @GetMapping("/api/invoices/{invoiceId}/payments")
    public List<PaymentView> listByInvoice(@PathVariable("invoiceId") String invoiceId) {
        return payments.listByInvoice(invoiceId).stream()
                .map(payment -> PaymentViewMapper.toPaymentView(payment, false))
                .toList();
    }

    @GetMapping("/api/payments/{paymentId}")
    public PaymentView getById(@PathVariable("paymentId") String paymentId) {
        return PaymentViewMapper.toPaymentView(payments.getById(paymentId), false);
    }

    private static HttpStatus resolveStatus(PaymentWriteResult result) {
        if (result.replayed()) {
            return HttpStatus.OK;
        }
        return result.payment().status() == PaymentStatus.PENDING
                ? HttpStatus.ACCEPTED
                : HttpStatus.CREATED;
    }
}
