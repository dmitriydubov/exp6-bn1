package com.example.billing.application;

import com.example.billing.domain.Money;
import com.example.billing.domain.Refund;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RefundRepository {

    Optional<Refund> findById(String id);

    Optional<Refund> findByIdForUpdate(String id);

    Optional<Refund> findByIdempotencyKey(String paymentId, String idempotencyKey);

    List<Refund> findByPayment(String paymentId);

    Money sumPendingAmountByPayment(String paymentId);

    List<Refund> findStuckPending(Instant cutoffInclusive, int limit);

    boolean insertIfAbsent(Refund refund);

    boolean updateFromPending(Refund refund);
}
