package com.example.billing.application;

import com.example.billing.domain.Account;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.Money;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentGatewayEvent;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * In-memory test fixture for payment, refund, webhook, reconciliation, and outbox unit tests.
 */
public final class PaymentTestFixture {

    public static final Instant T0 = Instant.parse("2027-03-10T12:00:00Z");
    public static final String DEFAULT_SECRET = "local-dev-secret";

    public final BillingTestFixture billing = new BillingTestFixture();

    private final Map<String, Refund> refundMap = new LinkedHashMap<>();
    private final Map<String, OutboxEvent> outboxMap = new LinkedHashMap<>();
    private final Map<String, PaymentGatewayEvent> gatewayEventMap = new LinkedHashMap<>();
    private final AtomicLong outboxSeq = new AtomicLong(1L);

    private Payment racedPaymentWinner;
    private Refund racedRefundWinner;

    public final List<PaymentGateway.ChargeRequest> chargeRequests = new ArrayList<>();
    public final List<String> chargeLookups = new ArrayList<>();
    public final List<PaymentGateway.RefundRequest> refundRequests = new ArrayList<>();
    public final List<String> refundLookups = new ArrayList<>();
    public final List<Duration> recordedSleeps = new ArrayList<>();

    private final Deque<PaymentGateway.ChargeResult> chargeResults = new ArrayDeque<>();
    private final Deque<PaymentGateway.ChargeLookupResult> chargeLookupResults = new ArrayDeque<>();
    private final Deque<PaymentGateway.RefundResult> refundResults = new ArrayDeque<>();
    private final Deque<PaymentGateway.RefundLookupResult> refundLookupResults = new ArrayDeque<>();
    private PaymentGateway.ChargeResult defaultChargeResult = new PaymentGateway.ChargeResult.Succeeded("ch_1");
    private PaymentGateway.RefundResult defaultRefundResult = new PaymentGateway.RefundResult.Succeeded("re_1");
    private PaymentGateway.ChargeLookupResult defaultChargeLookup = new PaymentGateway.ChargeLookupResult.Pending("ch_1");
    private PaymentGateway.RefundLookupResult defaultRefundLookup = new PaymentGateway.RefundLookupResult.NotFound();
    private int interruptOnSleepIndex = -1;

    public final PaymentRepository payments = new PaymentRepository() {
        @Override
        public Optional<Payment> findById(String id) {
            return billing.payments.findById(id);
        }

        @Override
        public Optional<Payment> findByIdForUpdate(String id) {
            return billing.payments.findByIdForUpdate(id);
        }

        @Override
        public Optional<Payment> findByIdempotencyKey(String invoiceId, String idempotencyKey) {
            return billing.payments.findByIdempotencyKey(invoiceId, idempotencyKey);
        }

        @Override
        public Optional<Payment> findPendingByInvoice(String invoiceId) {
            return billing.payments.findPendingByInvoice(invoiceId);
        }

        @Override
        public List<Payment> findByInvoice(String invoiceId) {
            return billing.payments.findByInvoice(invoiceId);
        }

        @Override
        public List<Payment> findStuckPending(Instant cutoffInclusive, int limit) {
            return billing.payments.findStuckPending(cutoffInclusive, limit);
        }

        @Override
        public boolean insertIfAbsent(Payment payment) {
            return billing.payments.insertIfAbsent(payment);
        }

        @Override
        public boolean updateFromPending(Payment payment) {
            if (racedPaymentWinner != null) {
                billing.payments.updateFromPending(racedPaymentWinner);
                racedPaymentWinner = null;
                return false;
            }
            return billing.payments.updateFromPending(payment);
        }

        @Override
        public void updateRefunded(String paymentId, Money refundedAmount, PaymentStatus status, Instant updatedAt) {
            billing.payments.updateRefunded(paymentId, refundedAmount, status, updatedAt);
        }
    };

    public final RefundRepository refunds = new RefundRepository() {
        @Override
        public Optional<Refund> findById(String id) {
            return Optional.ofNullable(refundMap.get(id));
        }

        @Override
        public Optional<Refund> findByIdForUpdate(String id) {
            return findById(id);
        }

        @Override
        public Optional<Refund> findByIdempotencyKey(String paymentId, String idempotencyKey) {
            return refundMap.values().stream()
                    .filter(r -> r.paymentId().equals(paymentId) && r.idempotencyKey().equals(idempotencyKey))
                    .findFirst();
        }

        @Override
        public List<Refund> findByPayment(String paymentId) {
            return refundMap.values().stream().filter(r -> r.paymentId().equals(paymentId)).toList();
        }

        @Override
        public Money sumPendingAmountByPayment(String paymentId) {
            Money sum = Money.ZERO;
            for (Refund r : refundMap.values()) {
                if (r.paymentId().equals(paymentId) && r.status() == RefundStatus.PENDING) {
                    sum = sum.add(r.amount());
                }
            }
            return sum;
        }

        @Override
        public List<Refund> findStuckPending(Instant cutoffInclusive, int limit) {
            return refundMap.values().stream()
                    .filter(r -> r.status() == RefundStatus.PENDING && !r.createdAt().isAfter(cutoffInclusive))
                    .limit(limit)
                    .toList();
        }

        @Override
        public boolean insertIfAbsent(Refund refund) {
            boolean dup = refundMap.values().stream().anyMatch(
                    r -> r.paymentId().equals(refund.paymentId()) && r.idempotencyKey().equals(refund.idempotencyKey()));
            if (dup || refundMap.containsKey(refund.id())) {
                return false;
            }
            refundMap.put(refund.id(), refund);
            return true;
        }

        @Override
        public boolean updateFromPending(Refund refund) {
            if (racedRefundWinner != null) {
                refundMap.put(racedRefundWinner.id(), racedRefundWinner);
                racedRefundWinner = null;
                return false;
            }
            Refund cur = refundMap.get(refund.id());
            if (cur == null || cur.status() != RefundStatus.PENDING) {
                return false;
            }
            refundMap.put(refund.id(), refund);
            return true;
        }
    };

    public final OutboxEventRepository outbox = new OutboxEventRepository() {
        @Override
        public void insert(OutboxEvent event) {
            long seq = outboxSeq.getAndIncrement();
            outboxMap.put(event.id(), new OutboxEvent(event.id(), seq, event.aggregateType(), event.aggregateId(),
                    event.eventType(), event.payload(), event.createdAt(), event.publishedAt()));
        }

        @Override
        public List<OutboxEvent> findUnpublished(int limit) {
            return outboxMap.values().stream()
                    .filter(e -> e.publishedAt() == null)
                    .limit(limit)
                    .toList();
        }

        @Override
        public boolean markPublished(String id, Instant publishedAt) {
            OutboxEvent cur = outboxMap.get(id);
            if (cur == null || cur.publishedAt() != null) {
                return false;
            }
            outboxMap.put(id, new OutboxEvent(cur.id(), cur.seq(), cur.aggregateType(), cur.aggregateId(),
                    cur.eventType(), cur.payload(), cur.createdAt(), publishedAt));
            return true;
        }
    };

    public final PaymentGatewayEventRepository gatewayEvents = event ->
            gatewayEventMap.putIfAbsent(event.eventId(), event) == null;

    public final PaymentGateway gateway = new PaymentGateway() {
        @Override
        public ChargeResult createCharge(ChargeRequest request) {
            chargeRequests.add(request);
            return chargeResults.isEmpty() ? defaultChargeResult : chargeResults.poll();
        }

        @Override
        public ChargeLookupResult getChargeByMerchantReference(String paymentId) {
            chargeLookups.add(paymentId);
            return chargeLookupResults.isEmpty() ? defaultChargeLookup : chargeLookupResults.poll();
        }

        @Override
        public RefundResult createRefund(RefundRequest request) {
            refundRequests.add(request);
            return refundResults.isEmpty() ? defaultRefundResult : refundResults.poll();
        }

        @Override
        public RefundLookupResult getRefundByMerchantReference(String refundId) {
            refundLookups.add(refundId);
            return refundLookupResults.isEmpty() ? defaultRefundLookup : refundLookupResults.poll();
        }
    };

    public final BackoffSleeper sleeper = duration -> {
        if (recordedSleeps.size() == interruptOnSleepIndex) {
            throw new InterruptedException("simulated interrupt");
        }
        recordedSleeps.add(duration);
    };

    public final PaymentTransactionService paymentTx = new PaymentTransactionService(
            billing.invoices, payments, outbox, billing.auditService, billing.ids, billing.clock);
    public final RefundTransactionService refundTx = new RefundTransactionService(
            payments, refunds, outbox, billing.auditService, billing.ids, billing.clock);
    public final OutboxTransactionService outboxTx = new OutboxTransactionService(outbox);

    public PaymentService paymentService = new PaymentService(
            paymentTx, payments, billing.invoices, gateway, sleeper, new RetrySettings(3, Duration.ofMillis(200)));
    public RefundService refundService = new RefundService(
            refundTx, payments, refunds, gateway, sleeper, new RetrySettings(3, Duration.ofMillis(200)));
    public WebhookSignatureVerifier signatureVerifier = new WebhookSignatureVerifier(
            new WebhookSettings(DEFAULT_SECRET, Duration.ofMinutes(5)), billing.clock);
    public WebhookService webhookService = new WebhookService(
            gatewayEvents, billing.invoices, payments, paymentTx, billing.clock);
    public ReconciliationService reconciliationService = new ReconciliationService(
            payments, refunds, gateway, paymentTx, refundTx, new ReconcileSettings(Duration.ofMinutes(15)), billing.clock);

    public Invoice createSampleOpenInvoice() {
        if (billing.plans.findByCode("PAY_M").isEmpty()) {
            billing.planService.create(new CreatePlanCommand(
                    "PAY_M", "Pay Monthly", "GROWTH", "MONTHLY", "60.25", 100L, "0.10"));
        }
        Account account = billing.accountService.create(
                new CreateAccountCommand("org-" + billing.ids.nextId(), "Org A"));
        return billing.subscriptionService.create(
                new CreateSubscriptionCommand(account.id(), "PAY_M", 2, "2027-03-01")).initialInvoice();
    }

    public List<OutboxEvent> allOutboxEvents() {
        return List.copyOf(outboxMap.values());
    }

    public int gatewayEventCount() {
        return gatewayEventMap.size();
    }

    public void enqueueChargeResults(PaymentGateway.ChargeResult... results) {
        chargeResults.clear();
        for (PaymentGateway.ChargeResult r : results) {
            chargeResults.add(r);
        }
    }

    public void setDefaultChargeResult(PaymentGateway.ChargeResult result) {
        this.defaultChargeResult = result;
    }

    public void enqueueChargeLookups(PaymentGateway.ChargeLookupResult... results) {
        chargeLookupResults.clear();
        for (PaymentGateway.ChargeLookupResult r : results) {
            chargeLookupResults.add(r);
        }
    }

    public void enqueueRefundResults(PaymentGateway.RefundResult... results) {
        refundResults.clear();
        for (PaymentGateway.RefundResult r : results) {
            refundResults.add(r);
        }
    }

    public void enqueueRefundLookups(PaymentGateway.RefundLookupResult... results) {
        refundLookupResults.clear();
        for (PaymentGateway.RefundLookupResult r : results) {
            refundLookupResults.add(r);
        }
    }

    public void setInterruptOnSleepIndex(int index) {
        this.interruptOnSleepIndex = index;
    }

    public void simulatePaymentUpdateRace(Payment winner) {
        this.racedPaymentWinner = winner;
    }

    public void simulateRefundUpdateRace(Refund winner) {
        this.racedRefundWinner = winner;
    }

    public static String signWebhook(String timestamp, byte[] rawBody, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(timestamp.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            mac.update(rawBody);
            return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
