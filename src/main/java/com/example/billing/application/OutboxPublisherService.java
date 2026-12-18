package com.example.billing.application;

import com.example.billing.domain.OutboxEvent;
import java.time.Clock;
import java.util.List;

/**
 * Polls unpublished outbox events in seq order, publishes outside transactions, and records published timestamps.
 */
public class OutboxPublisherService {

    private static final int BATCH_LIMIT = 100;

    private final OutboxEventRepository outbox;
    private final OutboxEventPublisher publisher;
    private final OutboxTransactionService outboxTx;
    private final Clock clock;

    public OutboxPublisherService(
            OutboxEventRepository outbox,
            OutboxEventPublisher publisher,
            OutboxTransactionService outboxTx,
            Clock clock
    ) {
        this.outbox = outbox;
        this.publisher = publisher;
        this.outboxTx = outboxTx;
        this.clock = clock;
    }

    public int publishPending() {
        List<OutboxEvent> batch = outbox.findUnpublished(BATCH_LIMIT);
        int published = 0;
        for (OutboxEvent event : batch) {
            try {
                publisher.publish(event);
            } catch (RuntimeException ex) {
                break;
            }
            outboxTx.markPublished(event.id(), clock.instant());
            published++;
        }
        return published;
    }
}
