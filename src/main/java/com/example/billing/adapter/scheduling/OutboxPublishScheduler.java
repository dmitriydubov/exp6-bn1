package com.example.billing.adapter.scheduling;

import com.example.billing.application.OutboxPublisherService;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Periodically publishes unpublished transactional outbox events.
 */
public class OutboxPublishScheduler {

    private final OutboxPublisherService outboxPublisherService;

    public OutboxPublishScheduler(OutboxPublisherService outboxPublisherService) {
        this.outboxPublisherService = outboxPublisherService;
    }

    @Scheduled(fixedDelayString = "${billing.outbox.publish-interval}")
    public void publishPendingEvents() {
        outboxPublisherService.publishPending();
    }
}
