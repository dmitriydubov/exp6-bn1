package com.example.billing.config;

import com.example.billing.adapter.gateway.HttpPaymentGateway;
import com.example.billing.adapter.outbox.LoggingOutboxPublisher;
import com.example.billing.adapter.persistence.JdbcOutboxEventRepository;
import com.example.billing.adapter.persistence.JdbcPaymentGatewayEventRepository;
import com.example.billing.adapter.persistence.JdbcPaymentRepository;
import com.example.billing.adapter.persistence.JdbcRefundRepository;
import com.example.billing.adapter.scheduling.OutboxPublishScheduler;
import com.example.billing.adapter.scheduling.ReconciliationScheduler;
import com.example.billing.application.AuditService;
import com.example.billing.application.BackoffSleeper;
import com.example.billing.application.IdGenerator;
import com.example.billing.application.InvoiceRepository;
import com.example.billing.application.OutboxEventPublisher;
import com.example.billing.application.OutboxEventRepository;
import com.example.billing.application.OutboxPublisherService;
import com.example.billing.application.OutboxTransactionService;
import com.example.billing.application.PaymentGateway;
import com.example.billing.application.PaymentGatewayEventRepository;
import com.example.billing.application.PaymentRepository;
import com.example.billing.application.PaymentService;
import com.example.billing.application.PaymentTransactionService;
import com.example.billing.application.ReconcileSettings;
import com.example.billing.application.ReconciliationService;
import com.example.billing.application.RefundRepository;
import com.example.billing.application.RefundService;
import com.example.billing.application.RefundTransactionService;
import com.example.billing.application.RetrySettings;
import com.example.billing.application.WebhookService;
import com.example.billing.application.WebhookSettings;
import com.example.billing.application.WebhookSignatureVerifier;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wires payment gateway repositories, HTTP adapter, orchestrators, transactional steps, and schedulers.
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties({GatewayProperties.class, PaymentProperties.class, OutboxProperties.class})
public class PaymentConfiguration {

    @Bean
    public PaymentRepository paymentRepository(JdbcClient jdbc) {
        return new JdbcPaymentRepository(jdbc);
    }

    @Bean
    public RefundRepository refundRepository(JdbcClient jdbc) {
        return new JdbcRefundRepository(jdbc);
    }

    @Bean
    public OutboxEventRepository outboxEventRepository(JdbcClient jdbc) {
        return new JdbcOutboxEventRepository(jdbc);
    }

    @Bean
    public PaymentGatewayEventRepository paymentGatewayEventRepository(JdbcClient jdbc) {
        return new JdbcPaymentGatewayEventRepository(jdbc);
    }

    @Bean
    @ConditionalOnMissingBean(BackoffSleeper.class)
    public BackoffSleeper backoffSleeper() {
        return Thread::sleep;
    }

    @Bean
    @ConditionalOnMissingBean(PaymentGateway.class)
    public PaymentGateway paymentGateway(GatewayProperties props, JsonMapper jsonMapper) {
        return new HttpPaymentGateway(
                props.baseUrl(),
                props.connectTimeout(),
                props.readTimeout(),
                props.currency(),
                jsonMapper
        );
    }

    @Bean
    @ConditionalOnMissingBean(OutboxEventPublisher.class)
    public OutboxEventPublisher outboxEventPublisher() {
        return new LoggingOutboxPublisher();
    }

    @Bean
    public PaymentTransactionService paymentTransactionService(
            InvoiceRepository invoices,
            PaymentRepository payments,
            OutboxEventRepository outbox,
            AuditService audit,
            IdGenerator ids,
            Clock clock
    ) {
        return new PaymentTransactionService(invoices, payments, outbox, audit, ids, clock);
    }

    @Bean
    public PaymentService paymentService(
            PaymentTransactionService tx,
            PaymentRepository payments,
            InvoiceRepository invoices,
            PaymentGateway gateway,
            BackoffSleeper sleeper,
            GatewayProperties props
    ) {
        return new PaymentService(
                tx,
                payments,
                invoices,
                gateway,
                sleeper,
                new RetrySettings(props.maxAttempts(), props.initialBackoff())
        );
    }

    @Bean
    public RefundTransactionService refundTransactionService(
            PaymentRepository payments,
            RefundRepository refunds,
            OutboxEventRepository outbox,
            AuditService audit,
            IdGenerator ids,
            Clock clock
    ) {
        return new RefundTransactionService(payments, refunds, outbox, audit, ids, clock);
    }

    @Bean
    public RefundService refundService(
            RefundTransactionService tx,
            PaymentRepository payments,
            RefundRepository refunds,
            PaymentGateway gateway,
            BackoffSleeper sleeper,
            GatewayProperties props
    ) {
        return new RefundService(
                tx,
                payments,
                refunds,
                gateway,
                sleeper,
                new RetrySettings(props.maxAttempts(), props.initialBackoff())
        );
    }

    @Bean
    public WebhookSignatureVerifier webhookSignatureVerifier(GatewayProperties props, Clock clock) {
        return new WebhookSignatureVerifier(
                new WebhookSettings(props.webhookSecret(), props.signatureTolerance()),
                clock
        );
    }

    @Bean
    public WebhookService webhookService(
            PaymentGatewayEventRepository gatewayEvents,
            InvoiceRepository invoices,
            PaymentRepository payments,
            PaymentTransactionService paymentTx,
            Clock clock
    ) {
        return new WebhookService(gatewayEvents, invoices, payments, paymentTx, clock);
    }

    @Bean
    public ReconciliationService reconciliationService(
            PaymentRepository payments,
            RefundRepository refunds,
            PaymentGateway gateway,
            PaymentTransactionService paymentTx,
            RefundTransactionService refundTx,
            PaymentProperties props,
            Clock clock
    ) {
        return new ReconciliationService(
                payments,
                refunds,
                gateway,
                paymentTx,
                refundTx,
                new ReconcileSettings(props.stuckAfter()),
                clock
        );
    }

    @Bean
    public ReconciliationScheduler reconciliationScheduler(ReconciliationService reconciliationService) {
        return new ReconciliationScheduler(reconciliationService);
    }

    @Bean
    public OutboxTransactionService outboxTransactionService(OutboxEventRepository outbox) {
        return new OutboxTransactionService(outbox);
    }

    @Bean
    public OutboxPublisherService outboxPublisherService(
            OutboxEventRepository outbox,
            OutboxEventPublisher publisher,
            OutboxTransactionService outboxTx,
            Clock clock
    ) {
        return new OutboxPublisherService(outbox, publisher, outboxTx, clock);
    }

    @Bean
    public OutboxPublishScheduler outboxPublishScheduler(OutboxPublisherService outboxPublisherService) {
        return new OutboxPublishScheduler(outboxPublisherService);
    }
}
