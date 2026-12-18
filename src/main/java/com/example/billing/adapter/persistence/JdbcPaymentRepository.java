package com.example.billing.adapter.persistence;

import com.example.billing.application.PaymentRepository;
import com.example.billing.domain.Money;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Relational persistence adapter for invoice payments.
 */
public class JdbcPaymentRepository implements PaymentRepository {

    private static final String COLUMNS =
            "id, invoice_id, account_id, idempotency_key, amount, refunded_amount, "
            + "status, charge_id, failure_reason, attempts, created_at, updated_at";

    private final JdbcClient jdbc;

    public JdbcPaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Payment> findById(String id) {
        String sql = "SELECT " + COLUMNS + " FROM payments WHERE id = :id";
        return JdbcRepositorySupport.queryOptional(jdbc, sql, Map.of("id", id), JdbcPaymentRepository::mapPayment);
    }

    @Override
    public Optional<Payment> findByIdForUpdate(String id) {
        String sql = "SELECT " + COLUMNS + " FROM payments WHERE id = :id FOR UPDATE";
        return JdbcRepositorySupport.queryOptional(jdbc, sql, Map.of("id", id), JdbcPaymentRepository::mapPayment);
    }

    @Override
    public Optional<Payment> findByIdempotencyKey(String invoiceId, String idempotencyKey) {
        String sql = "SELECT " + COLUMNS + " FROM payments WHERE invoice_id = :invoiceId AND idempotency_key = :key";
        return JdbcRepositorySupport.queryOptional(
                jdbc,
                sql,
                JdbcRepositorySupport.params("invoiceId", invoiceId, "key", idempotencyKey),
                JdbcPaymentRepository::mapPayment
        );
    }

    @Override
    public Optional<Payment> findPendingByInvoice(String invoiceId) {
        String sql = "SELECT " + COLUMNS + " FROM payments WHERE invoice_id = :invoiceId AND status = 'PENDING' "
                + "ORDER BY seq ASC LIMIT 1";
        return JdbcRepositorySupport.queryOptional(
                jdbc,
                sql,
                Map.of("invoiceId", invoiceId),
                JdbcPaymentRepository::mapPayment
        );
    }

    @Override
    public List<Payment> findByInvoice(String invoiceId) {
        String sql = "SELECT " + COLUMNS + " FROM payments WHERE invoice_id = :invoiceId ORDER BY seq ASC";
        return JdbcRepositorySupport.queryList(
                jdbc,
                sql,
                Map.of("invoiceId", invoiceId),
                JdbcPaymentRepository::mapPayment
        );
    }

    @Override
    public List<Payment> findStuckPending(Instant cutoffInclusive, int limit) {
        String sql = "SELECT " + COLUMNS + " FROM payments WHERE status = 'PENDING' AND created_at <= :cutoff "
                + "ORDER BY seq ASC LIMIT :limit";
        return JdbcRepositorySupport.queryList(
                jdbc,
                sql,
                JdbcRepositorySupport.params("cutoff", JdbcRepositorySupport.toUtc(cutoffInclusive), "limit", limit),
                JdbcPaymentRepository::mapPayment
        );
    }

    @Override
    public boolean insertIfAbsent(Payment payment) {
        return JdbcRepositorySupport.tryInsertRow(
                jdbc,
                "payments",
                COLUMNS,
                payment.id(),
                payment.invoiceId(),
                payment.accountId(),
                payment.idempotencyKey(),
                payment.amount().asBigDecimal(),
                payment.refundedAmount().asBigDecimal(),
                payment.status().name(),
                payment.chargeId(),
                payment.failureReason(),
                payment.attempts(),
                JdbcRepositorySupport.toUtc(payment.createdAt()),
                JdbcRepositorySupport.toUtc(payment.updatedAt())
        );
    }

    @Override
    public boolean updateFromPending(Payment payment) {
        String sql = "UPDATE payments SET status = :status, charge_id = :chargeId, failure_reason = :failureReason, "
                + "attempts = :attempts, updated_at = :updatedAt WHERE id = :id AND status = 'PENDING'";
        int updated = JdbcRepositorySupport.execute(
                jdbc,
                sql,
                JdbcRepositorySupport.params(
                        "status", payment.status().name(),
                        "chargeId", payment.chargeId(),
                        "failureReason", payment.failureReason(),
                        "attempts", payment.attempts(),
                        "updatedAt", JdbcRepositorySupport.toUtc(payment.updatedAt()),
                        "id", payment.id()
                )
        );
        return updated > 0;
    }

    @Override
    public void updateRefunded(String paymentId, Money refundedAmount, PaymentStatus status, Instant updatedAt) {
        String sql = "UPDATE payments SET refunded_amount = :refundedAmount, status = :status, "
                + "updated_at = :updatedAt WHERE id = :id";
        JdbcRepositorySupport.execute(
                jdbc,
                sql,
                JdbcRepositorySupport.params(
                        "refundedAmount", refundedAmount.asBigDecimal(),
                        "status", status.name(),
                        "updatedAt", JdbcRepositorySupport.toUtc(updatedAt),
                        "id", paymentId
                )
        );
    }

    private static Payment mapPayment(ResultSet rs) throws SQLException {
        return new Payment(
                rs.getString("id"),
                rs.getString("invoice_id"),
                rs.getString("account_id"),
                rs.getString("idempotency_key"),
                Money.ofDecimal(rs.getBigDecimal("amount")),
                Money.ofDecimal(rs.getBigDecimal("refunded_amount")),
                PaymentStatus.valueOf(rs.getString("status")),
                rs.getString("charge_id"),
                rs.getString("failure_reason"),
                rs.getInt("attempts"),
                JdbcRepositorySupport.readInstant(rs, "created_at"),
                JdbcRepositorySupport.readInstant(rs, "updated_at")
        );
    }
}
