package com.example.billing.application;

import com.example.billing.domain.Money;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface PaymentRepository {

    Optional<Payment> findById(String id);

    Optional<Payment> findByIdForUpdate(String id);

    Optional<Payment> findByIdempotencyKey(String invoiceId, String idempotencyKey);

    Optional<Payment> findPendingByInvoice(String invoiceId);

    List<Payment> findByInvoice(String invoiceId);

    List<Payment> findStuckPending(Instant cutoffInclusive, int limit);

    boolean insertIfAbsent(Payment payment);

    boolean updateFromPending(Payment payment);

    void updateRefunded(String paymentId, Money refundedAmount, PaymentStatus status, Instant updatedAt);
}
