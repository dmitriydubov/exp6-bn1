package com.example.billing.application;

import java.time.Duration;

/**
 * Port for waiting between gateway retry attempts.
 */
@FunctionalInterface
public interface BackoffSleeper {

    void sleep(Duration duration) throws InterruptedException;
}
