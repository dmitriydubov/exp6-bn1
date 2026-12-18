package com.example.billing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.scheduling.OutboxPublishScheduler;
import com.example.billing.adapter.scheduling.ReconciliationScheduler;
import com.example.billing.application.OutboxPublisherService;
import com.example.billing.application.OutboxTransactionService;
import com.example.billing.application.PaymentService;
import com.example.billing.application.PaymentTransactionService;
import com.example.billing.application.ReconciliationService;
import com.example.billing.application.RefundService;
import com.example.billing.application.RefundTransactionService;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

class ArchitectureAndClockTest {

    private static final Path MAIN_JAVA = Path.of("src/main/java/com/example/billing");

    @Test
    @Tag("risk-time")
    @DisplayName("AC-39: production code uses only Clock for time and never Instant.now or System.currentTimeMillis")
    void forbidsWallClockCallsInProductionCode() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path file : javaFiles(MAIN_JAVA)) {
            String content = Files.readString(file);
            if (content.contains("Instant.now(") || content.contains("System.currentTimeMillis(")) {
                violations.add(file.toString());
            }
        }
        assertEquals(List.of(), violations);
    }

    @Test
    @DisplayName("AC-40: enforces hexagonal package boundaries and separate transactional beans")
    void enforcesLayerBoundariesAndSeparateTransactionBeans() throws IOException {
        for (Path file : javaFiles(MAIN_JAVA.resolve("domain"))) {
            String content = Files.readString(file);
            assertFalse(content.contains("import org.springframework."), "Spring in domain: " + file);
            assertFalse(content.contains("import tools.jackson."), "Jackson3 in domain: " + file);
            assertFalse(content.contains("import com.fasterxml.jackson."), "Jackson2 in domain: " + file);
            assertFalse(content.contains("import java.sql."), "JDBC in domain: " + file);
            assertFalse(content.contains("import java.net.http."), "HTTP in domain: " + file);
        }

        for (Path file : javaFiles(MAIN_JAVA.resolve("application"))) {
            String content = Files.readString(file);
            assertFalse(content.contains("RestClient"), "RestClient in application: " + file);
            assertFalse(content.contains("import tools.jackson."), "Jackson in application: " + file);
            assertFalse(content.contains("import java.net.http."), "HttpClient in application: " + file);
        }

        assertNotEquals(PaymentService.class, PaymentTransactionService.class);
        assertNotEquals(RefundService.class, RefundTransactionService.class);
        assertNotEquals(OutboxPublisherService.class, OutboxTransactionService.class);

        Field[] reconcileFields = ReconciliationScheduler.class.getDeclaredFields();
        assertEquals(1, reconcileFields.length);
        assertEquals(ReconciliationService.class, reconcileFields[0].getType());

        Field[] outboxFields = OutboxPublishScheduler.class.getDeclaredFields();
        assertEquals(1, outboxFields.length);
        assertEquals(OutboxPublisherService.class, outboxFields[0].getType());
        assertTrue(Files.exists(MAIN_JAVA.resolve("adapter/gateway/HttpPaymentGateway.java")));
    }

    private static List<Path> javaFiles(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(p -> p.toString().endsWith(".java")).toList();
        }
    }
}
