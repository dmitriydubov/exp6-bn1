package com.example.billing.adapter.gateway;

import com.example.billing.application.PaymentGateway;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP adapter to the external payment gateway built on Spring RestClient with explicit timeouts.
 */
public class HttpPaymentGateway implements PaymentGateway {

    private static final int MAX_GATEWAY_FIELD_LENGTH = 200;

    private final RestClient restClient;
    private final JsonMapper jsonMapper;
    private final String currency;

    public HttpPaymentGateway(
            String baseUrl,
            Duration connectTimeout,
            Duration readTimeout,
            String currency,
            JsonMapper jsonMapper
    ) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .build();
        this.currency = currency;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public ChargeResult createCharge(ChargeRequest request) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("merchantReference", request.paymentId());
        payload.put("amount", request.amount().toString());
        payload.put("currency", currency);
        payload.put("description", "Invoice " + request.invoiceId());
        try {
            byte[] body = jsonMapper.writeValueAsBytes(payload);
            return restClient.post()
                    .uri("/v1/charges")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Idempotency-Key", request.paymentId())
                    .body(body)
                    .exchange((req, res) -> mapCreateChargeResponse(res.getStatusCode().value(), res.getBody().readAllBytes()));
        } catch (RestClientException | JacksonException ex) {
            return new ChargeResult.TemporaryError();
        }
    }

    @Override
    public ChargeLookupResult getChargeByMerchantReference(String paymentId) {
        try {
            return restClient.get()
                    .uri("/v1/charges?merchantReference={ref}", paymentId)
                    .exchange((req, res) -> mapChargeLookupResponse(res.getStatusCode().value(), res.getBody().readAllBytes()));
        } catch (RestClientException ex) {
            return new ChargeLookupResult.TemporaryError();
        }
    }

    @Override
    public RefundResult createRefund(RefundRequest request) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("chargeId", request.chargeId());
        payload.put("merchantReference", request.refundId());
        payload.put("amount", request.amount().toString());
        try {
            byte[] body = jsonMapper.writeValueAsBytes(payload);
            return restClient.post()
                    .uri("/v1/refunds")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Idempotency-Key", request.refundId())
                    .body(body)
                    .exchange((req, res) -> mapCreateRefundResponse(res.getStatusCode().value(), res.getBody().readAllBytes()));
        } catch (RestClientException | JacksonException ex) {
            return new RefundResult.TemporaryError();
        }
    }

    @Override
    public RefundLookupResult getRefundByMerchantReference(String refundId) {
        try {
            return restClient.get()
                    .uri("/v1/refunds?merchantReference={ref}", refundId)
                    .exchange((req, res) -> mapRefundLookupResponse(res.getStatusCode().value(), res.getBody().readAllBytes()));
        } catch (RestClientException ex) {
            return new RefundLookupResult.TemporaryError();
        }
    }

    private ChargeResult mapCreateChargeResponse(int status, byte[] body) {
        if (status == 201) {
            ParsedCharge parsed = parseChargeBody(body);
            if (parsed == null) {
                return new ChargeResult.TemporaryError();
            }
            return switch (parsed.status()) {
                case "SUCCEEDED" -> new ChargeResult.Succeeded(parsed.chargeId());
                case "PENDING" -> new ChargeResult.Pending(parsed.chargeId());
                case "DECLINED" -> new ChargeResult.Declined(parsed.chargeId(), parsed.declineCode());
                default -> new ChargeResult.TemporaryError();
            };
        }
        if (isRejectedStatus(status)) {
            return new ChargeResult.Rejected(status);
        }
        return new ChargeResult.TemporaryError();
    }

    private ChargeLookupResult mapChargeLookupResponse(int status, byte[] body) {
        if (status == 200) {
            ParsedCharge parsed = parseChargeBody(body);
            if (parsed == null) {
                return new ChargeLookupResult.TemporaryError();
            }
            return switch (parsed.status()) {
                case "SUCCEEDED" -> new ChargeLookupResult.Succeeded(parsed.chargeId());
                case "PENDING" -> new ChargeLookupResult.Pending(parsed.chargeId());
                case "DECLINED" -> new ChargeLookupResult.Declined(parsed.chargeId(), parsed.declineCode());
                default -> new ChargeLookupResult.TemporaryError();
            };
        }
        if (status == 404) {
            return new ChargeLookupResult.NotFound();
        }
        return new ChargeLookupResult.TemporaryError();
    }

    private RefundResult mapCreateRefundResponse(int status, byte[] body) {
        if (status == 201) {
            ParsedRefund parsed = parseRefundBody(body);
            if (parsed == null) {
                return new RefundResult.TemporaryError();
            }
            return switch (parsed.status()) {
                case "SUCCEEDED" -> new RefundResult.Succeeded(parsed.refundId());
                case "FAILED" -> new RefundResult.Failed(parsed.refundId());
                default -> new RefundResult.TemporaryError();
            };
        }
        if (isRejectedStatus(status)) {
            return new RefundResult.Rejected(status);
        }
        return new RefundResult.TemporaryError();
    }

    private RefundLookupResult mapRefundLookupResponse(int status, byte[] body) {
        if (status == 200) {
            ParsedRefund parsed = parseRefundBody(body);
            if (parsed == null) {
                return new RefundLookupResult.TemporaryError();
            }
            return switch (parsed.status()) {
                case "SUCCEEDED" -> new RefundLookupResult.Succeeded(parsed.refundId());
                case "FAILED" -> new RefundLookupResult.Failed(parsed.refundId());
                default -> new RefundLookupResult.TemporaryError();
            };
        }
        if (status == 404) {
            return new RefundLookupResult.NotFound();
        }
        return new RefundLookupResult.TemporaryError();
    }

    private ParsedCharge parseChargeBody(byte[] body) {
        JsonNode root = parseJsonObject(body);
        if (root == null) {
            return null;
        }
        String chargeId = readRequiredGatewayId(root, "chargeId");
        String status = readRequiredStatus(root, "status");
        if (chargeId == null || status == null) {
            return null;
        }
        JsonNode declineNode = root.get("declineCode");
        String declineCode = null;
        if (declineNode != null && !declineNode.isNull()) {
            if (!declineNode.isString()) {
                return null;
            }
            String raw = declineNode.asString();
            if (raw.length() > MAX_GATEWAY_FIELD_LENGTH) {
                return null;
            }
            declineCode = raw.isBlank() ? null : raw.trim();
        }
        return new ParsedCharge(chargeId, status, declineCode);
    }

    private ParsedRefund parseRefundBody(byte[] body) {
        JsonNode root = parseJsonObject(body);
        if (root == null) {
            return null;
        }
        String refundId = readRequiredGatewayId(root, "refundId");
        String status = readRequiredStatus(root, "status");
        if (refundId == null || status == null) {
            return null;
        }
        return new ParsedRefund(refundId, status);
    }

    private JsonNode parseJsonObject(byte[] body) {
        if (body == null || body.length == 0) {
            return null;
        }
        try {
            JsonNode root = jsonMapper.readTree(body);
            return root != null && root.isObject() ? root : null;
        } catch (JacksonException ex) {
            return null;
        }
    }

    private static String readRequiredGatewayId(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || !node.isString()) {
            return null;
        }
        String value = node.asString();
        if (value.isBlank() || value.length() > MAX_GATEWAY_FIELD_LENGTH) {
            return null;
        }
        return value.trim();
    }

    private static String readRequiredStatus(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || !node.isString()) {
            return null;
        }
        String value = node.asString();
        return value.isBlank() ? null : value.trim();
    }

    private static boolean isRejectedStatus(int status) {
        return status == 400 || status == 409 || status == 422;
    }

    private record ParsedCharge(String chargeId, String status, String declineCode) {
    }

    private record ParsedRefund(String refundId, String status) {
    }
}
