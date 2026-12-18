package com.example.billing.domain;

import java.time.Instant;

public record OutboxEvent(
        String id,
        long seq,
        String aggregateType,
        String aggregateId,
        String eventType,
        String payload,
        Instant createdAt,
        Instant publishedAt
) {
}
