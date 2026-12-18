package com.example.billing.application;

import java.time.Duration;

public record RetrySettings(int maxAttempts, Duration initialBackoff) {
}
