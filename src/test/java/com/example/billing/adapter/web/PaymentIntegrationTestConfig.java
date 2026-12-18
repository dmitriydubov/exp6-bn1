package com.example.billing.adapter.web;

import com.example.billing.application.PaymentGateway;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Shared test configuration providing a mutable UTC clock and a transaction-absence guard on PaymentGateway.
 */
@TestConfiguration
public class PaymentIntegrationTestConfig {

    public static final class GatewayTxMonitor {
        public final AtomicInteger createChargeCalls = new AtomicInteger();
        public final AtomicInteger getChargeCalls = new AtomicInteger();
        public final AtomicInteger createRefundCalls = new AtomicInteger();
        public final AtomicInteger getRefundCalls = new AtomicInteger();
        public final AtomicInteger txViolations = new AtomicInteger();

        public void reset() {
            createChargeCalls.set(0);
            getChargeCalls.set(0);
            createRefundCalls.set(0);
            getRefundCalls.set(0);
            txViolations.set(0);
        }

        private void assertNoActiveTx() {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                txViolations.incrementAndGet();
                throw new AssertionError("PaymentGateway called inside an active database transaction");
            }
        }
    }

    @Bean
    public MutableTestClock testClock() {
        return new MutableTestClock();
    }

    @Bean
    public GatewayTxMonitor gatewayTxMonitor() {
        return new GatewayTxMonitor();
    }

    @Bean
    public static BeanPostProcessor gatewayTxGuardProcessor(GatewayTxMonitor monitor) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                if (bean instanceof PaymentGateway delegate) {
                    return new PaymentGateway() {
                        @Override
                        public ChargeResult createCharge(ChargeRequest request) {
                            monitor.assertNoActiveTx();
                            monitor.createChargeCalls.incrementAndGet();
                            return delegate.createCharge(request);
                        }

                        @Override
                        public ChargeLookupResult getChargeByMerchantReference(String paymentId) {
                            monitor.assertNoActiveTx();
                            monitor.getChargeCalls.incrementAndGet();
                            return delegate.getChargeByMerchantReference(paymentId);
                        }

                        @Override
                        public RefundResult createRefund(RefundRequest request) {
                            monitor.assertNoActiveTx();
                            monitor.createRefundCalls.incrementAndGet();
                            return delegate.createRefund(request);
                        }

                        @Override
                        public RefundLookupResult getRefundByMerchantReference(String refundId) {
                            monitor.assertNoActiveTx();
                            monitor.getRefundCalls.incrementAndGet();
                            return delegate.getRefundByMerchantReference(refundId);
                        }
                    };
                }
                return bean;
            }
        };
    }

    static Clock asClock(MutableTestClock clock) {
        return clock;
    }
}
