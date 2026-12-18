package com.example.billing.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "billing.gateway")
public record GatewayProperties(
        String baseUrl,
        Duration connectTimeout,
        Duration readTimeout,
        int maxAttempts,
        Duration initialBackoff,
        String currency,
        String webhookSecret,
        Duration signatureTolerance
) {

    @Override
    public String toString() {
        return "GatewayProperties[baseUrl=" + baseUrl
                + ", connectTimeout=" + connectTimeout
                + ", readTimeout=" + readTimeout
                + ", maxAttempts=" + maxAttempts
                + ", initialBackoff=" + initialBackoff
                + ", currency=" + currency
                + ", signatureTolerance=" + signatureTolerance + "]";
    }
}
