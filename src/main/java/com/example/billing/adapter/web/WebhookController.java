package com.example.billing.adapter.web;

import com.example.billing.adapter.web.PaymentViews.WebhookView;
import com.example.billing.application.BillingException;
import com.example.billing.application.WebhookEventCommand;
import com.example.billing.application.WebhookProcessResult;
import com.example.billing.application.WebhookService;
import com.example.billing.application.WebhookSignatureVerifier;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP endpoint for HMAC-signed payment gateway webhook deliveries.
 */
@RestController
public class WebhookController {

    private final WebhookSignatureVerifier signatureVerifier;
    private final WebhookService webhookService;
    private final JsonMapper jsonMapper;

    public WebhookController(
            WebhookSignatureVerifier signatureVerifier,
            WebhookService webhookService,
            JsonMapper jsonMapper
    ) {
        this.signatureVerifier = signatureVerifier;
        this.webhookService = webhookService;
        this.jsonMapper = jsonMapper;
    }

    @PostMapping("/api/payment-gateway/webhooks")
    public WebhookView receive(
            @RequestHeader(value = "Gateway-Signature", required = false) String signatureHeader,
            @RequestBody(required = false) byte[] rawBody
    ) {
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        signatureVerifier.verify(signatureHeader, body);
        WebhookEventCommand cmd = parsePayload(body);
        WebhookProcessResult result = webhookService.processEvent(cmd);
        return PaymentViewMapper.toWebhookView(result);
    }

    private WebhookEventCommand parsePayload(byte[] body) {
        if (body.length == 0) {
            throw BillingException.invalid("body");
        }
        JsonNode root;
        try {
            root = jsonMapper.readTree(body);
        } catch (JacksonException ex) {
            throw BillingException.invalid("body", ex);
        }
        if (root == null || !root.isObject()) {
            throw BillingException.invalid("body");
        }
        return new WebhookEventCommand(
                readOptionalString(root, "eventId"),
                readOptionalString(root, "type"),
                readOptionalString(root, "chargeId"),
                readOptionalString(root, "merchantReference"),
                readOptionalString(root, "occurredAt"),
                readOptionalString(root, "declineCode")
        );
    }

    private static String readOptionalString(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw BillingException.invalid(field);
        }
        return node.asString();
    }
}
