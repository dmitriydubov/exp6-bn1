package com.example.billing.adapter.persistence;

import com.example.billing.application.RefundRepository;
import com.example.billing.domain.Money;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Relational persistence adapter for partial payment refunds.
 */
public class JdbcRefundRepository implements RefundRepository {

    private static final String COLUMNS =
            "id, payment_id, idempotency_key, amount, status, gateway_refund_id, failure_reason, created_at, updated_at";

    private final JdbcClient jdbc;

    public JdbcRefundRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Refund> findById(String id) {
        String sql = "SELECT " + COLUMNS + " FROM refunds WHERE id = :id";
        return JdbcRepositorySupport.queryOptional(jdbc, sql, Map.of("id", id), JdbcRefundRepository::mapRefund);
    }

    @Override
    public Optional<Refund> findByIdForUpdate(String id) {
        String sql = "SELECT " + COLUMNS + " FROM refunds WHERE id = :id FOR UPDATE";
        return JdbcRepositorySupport.queryOptional(jdbc, sql, Map.of("id", id), JdbcRefundRepository::mapRefund);
    }

    @Override
    public Optional<Refund> findByIdempotencyKey(String paymentId, String idempotencyKey) {
        String sql = "SELECT " + COLUMNS + " FROM refunds WHERE payment_id = :paymentId AND idempotency_key = :key";
        return JdbcRepositorySupport.queryOptional(
                jdbc,
                sql,
                JdbcRepositorySupport.params("paymentId", paymentId, "key", idempotencyKey),
                JdbcRefundRepository::mapRefund
        );
    }

    @Override
    public List<Refund> findByPayment(String paymentId) {
        String sql = "SELECT " + COLUMNS + " FROM refunds WHERE payment_id = :paymentId ORDER BY seq ASC";
        return JdbcRepositorySupport.queryList(
                jdbc,
                sql,
                Map.of("paymentId", paymentId),
                JdbcRefundRepository::mapRefund
        );
    }

    @Override
    public Money sumPendingAmountByPayment(String paymentId) {
        BigDecimal sum = jdbc.sql("SELECT COALESCE(SUM(amount), 0) FROM refunds "
                        + "WHERE payment_id = :paymentId AND status = 'PENDING'")
                .param("paymentId", paymentId)
                .query(BigDecimal.class)
                .single();
        return Money.ofDecimal(sum);
    }

    @Override
    public List<Refund> findStuckPending(Instant cutoffInclusive, int limit) {
        String sql = "SELECT " + COLUMNS + " FROM refunds WHERE status = 'PENDING' AND created_at <= :cutoff "
                + "ORDER BY seq ASC LIMIT :limit";
        return JdbcRepositorySupport.queryList(
                jdbc,
                sql,
                JdbcRepositorySupport.params("cutoff", JdbcRepositorySupport.toUtc(cutoffInclusive), "limit", limit),
                JdbcRefundRepository::mapRefund
        );
    }

    @Override
    public boolean insertIfAbsent(Refund refund) {
        return JdbcRepositorySupport.tryInsertRow(
                jdbc,
                "refunds",
                COLUMNS,
                refund.id(),
                refund.paymentId(),
                refund.idempotencyKey(),
                refund.amount().asBigDecimal(),
                refund.status().name(),
                refund.gatewayRefundId(),
                refund.failureReason(),
                JdbcRepositorySupport.toUtc(refund.createdAt()),
                JdbcRepositorySupport.toUtc(refund.updatedAt())
        );
    }

    @Override
    public boolean updateFromPending(Refund refund) {
        String sql = "UPDATE refunds SET status = :status, gateway_refund_id = :gatewayRefundId, "
                + "failure_reason = :failureReason, updated_at = :updatedAt WHERE id = :id AND status = 'PENDING'";
        int updated = JdbcRepositorySupport.execute(
                jdbc,
                sql,
                JdbcRepositorySupport.params(
                        "status", refund.status().name(),
                        "gatewayRefundId", refund.gatewayRefundId(),
                        "failureReason", refund.failureReason(),
                        "updatedAt", JdbcRepositorySupport.toUtc(refund.updatedAt()),
                        "id", refund.id()
                )
        );
        return updated > 0;
    }

    private static Refund mapRefund(ResultSet rs) throws SQLException {
        return new Refund(
                rs.getString("id"),
                rs.getString("payment_id"),
                rs.getString("idempotency_key"),
                Money.ofDecimal(rs.getBigDecimal("amount")),
                RefundStatus.valueOf(rs.getString("status")),
                rs.getString("gateway_refund_id"),
                rs.getString("failure_reason"),
                JdbcRepositorySupport.readInstant(rs, "created_at"),
                JdbcRepositorySupport.readInstant(rs, "updated_at")
        );
    }
}
