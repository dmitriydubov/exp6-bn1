package com.example.billing.application;

import com.example.billing.domain.Invoice;
import com.example.billing.domain.Money;
import java.time.Instant;

/**
 * Serializes flat outbox event payloads as RFC 8259 JSON objects without external libraries.
 */
final class OutboxPayloadCodec {

    private OutboxPayloadCodec() {
    }

    static String invoicePaid(Invoice invoice, String paymentId, Instant paidAt) {
        return jsonObject(
                "invoiceId", invoice.id(),
                "accountId", invoice.accountId(),
                "subscriptionId", invoice.subscriptionId(),
                "paymentId", paymentId,
                "amount", invoice.total().toString(),
                "paidAt", paidAt.toString()
        );
    }

    static String paymentFailed(String paymentId, String invoiceId, String reason) {
        return jsonObject(
                "paymentId", paymentId,
                "invoiceId", invoiceId,
                "reason", reason
        );
    }

    static String paymentRefunded(String paymentId, String refundId, Money amount, Money refundedTotal) {
        return jsonObject(
                "paymentId", paymentId,
                "refundId", refundId,
                "amount", amount.toString(),
                "refundedTotal", refundedTotal.toString()
        );
    }

    private static String jsonObject(String... keyValues) {
        StringBuilder sb = new StringBuilder(128);
        sb.append('{');
        for (int i = 0; i < keyValues.length; i += 2) {
            if (i > 0) {
                sb.append(',');
            }
            appendQuoted(sb, keyValues[i]);
            sb.append(':');
            appendQuoted(sb, keyValues[i + 1]);
        }
        sb.append('}');
        return sb.toString();
    }

    private static void appendQuoted(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
