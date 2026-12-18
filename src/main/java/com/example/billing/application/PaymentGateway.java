package com.example.billing.application;

import com.example.billing.domain.Money;

/**
 * Port to the external payment gateway for charge creation, refunds, and status lookups.
 */
public interface PaymentGateway {

    record ChargeRequest(String paymentId, Money amount, String invoiceId) {
    }

    record RefundRequest(String refundId, String chargeId, Money amount) {
    }

    sealed interface ChargeResult {
        record Succeeded(String chargeId) implements ChargeResult {
        }

        record Pending(String chargeId) implements ChargeResult {
        }

        record Declined(String chargeId, String declineCode) implements ChargeResult {
        }

        record Rejected(int httpStatus) implements ChargeResult {
        }

        record TemporaryError() implements ChargeResult {
        }
    }

    sealed interface ChargeLookupResult {
        record Succeeded(String chargeId) implements ChargeLookupResult {
        }

        record Pending(String chargeId) implements ChargeLookupResult {
        }

        record Declined(String chargeId, String declineCode) implements ChargeLookupResult {
        }

        record NotFound() implements ChargeLookupResult {
        }

        record TemporaryError() implements ChargeLookupResult {
        }
    }

    sealed interface RefundResult {
        record Succeeded(String refundId) implements RefundResult {
        }

        record Failed(String refundId) implements RefundResult {
        }

        record Rejected(int httpStatus) implements RefundResult {
        }

        record TemporaryError() implements RefundResult {
        }
    }

    sealed interface RefundLookupResult {
        record Succeeded(String refundId) implements RefundLookupResult {
        }

        record Failed(String refundId) implements RefundLookupResult {
        }

        record NotFound() implements RefundLookupResult {
        }

        record TemporaryError() implements RefundLookupResult {
        }
    }

    ChargeResult createCharge(ChargeRequest request);

    ChargeLookupResult getChargeByMerchantReference(String paymentId);

    RefundResult createRefund(RefundRequest request);

    RefundLookupResult getRefundByMerchantReference(String refundId);
}
