package com.example.billing.application;

import java.time.Instant;
import org.springframework.transaction.annotation.Transactional;

/**
 * Marks outbox events as published in an isolated transaction.
 */
public class OutboxTransactionService {

    private final OutboxEventRepository outbox;

    public OutboxTransactionService(OutboxEventRepository outbox) {
        this.outbox = outbox;
    }

    @Transactional
    public boolean markPublished(String eventId, Instant publishedAt) {
        return outbox.markPublished(eventId, publishedAt);
    }
}
