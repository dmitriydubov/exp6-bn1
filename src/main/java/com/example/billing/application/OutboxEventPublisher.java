package com.example.billing.application;

import com.example.billing.domain.OutboxEvent;

/**
 * Port for publishing transactional outbox events to downstream consumers.
 */
@FunctionalInterface
public interface OutboxEventPublisher {

    void publish(OutboxEvent event);
}
