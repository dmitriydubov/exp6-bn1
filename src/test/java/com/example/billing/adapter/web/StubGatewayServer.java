package com.example.billing.adapter.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * Local HTTP stub simulating the external payment gateway for integration tests.
 */
public final class StubGatewayServer implements AutoCloseable {

    public record RecordedRequest(
            String method,
            String path,
            String query,
            String contentType,
            String idempotencyKey,
            String body
    ) {
    }

    public record StubResponse(int status, String body, long delayMs) {
        public static StubResponse json(int status, String body) {
            return new StubResponse(status, body, 0L);
        }

        public static StubResponse delayed(int status, String body, long delayMs) {
            return new StubResponse(status, body, delayMs);
        }
    }

    private static final StubResponse DEFAULT_CHARGE_POST =
            StubResponse.json(201, "{\"chargeId\":\"ch_1\",\"status\":\"SUCCEEDED\",\"declineCode\":null}");
    private static final StubResponse DEFAULT_REFUND_POST =
            StubResponse.json(201, "{\"refundId\":\"re_1\",\"status\":\"SUCCEEDED\"}");
    private static final StubResponse DEFAULT_GET_NOT_FOUND = StubResponse.json(404, "{}");

    private final HttpServer server;
    private final ExecutorService executor;
    private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    private final Queue<StubResponse> postChargeQueue = new ConcurrentLinkedQueue<>();
    private final Queue<StubResponse> getChargeQueue = new ConcurrentLinkedQueue<>();
    private final Queue<StubResponse> postRefundQueue = new ConcurrentLinkedQueue<>();
    private final Queue<StubResponse> getRefundQueue = new ConcurrentLinkedQueue<>();
    private volatile Function<RecordedRequest, StubResponse> customHandler;
    private volatile StubResponse defaultChargePost = DEFAULT_CHARGE_POST;
    private volatile StubResponse defaultRefundPost = DEFAULT_REFUND_POST;
    private volatile StubResponse defaultChargeGet = DEFAULT_GET_NOT_FOUND;
    private volatile StubResponse defaultRefundGet = DEFAULT_GET_NOT_FOUND;

    public StubGatewayServer() {
        try {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to start stub gateway server", ex);
        }
        this.executor = Executors.newCachedThreadPool();
        this.server.setExecutor(executor);
        this.server.createContext("/", this::handle);
        this.server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void reset() {
        requests.clear();
        postChargeQueue.clear();
        getChargeQueue.clear();
        postRefundQueue.clear();
        getRefundQueue.clear();
        customHandler = null;
        defaultChargePost = DEFAULT_CHARGE_POST;
        defaultRefundPost = DEFAULT_REFUND_POST;
        defaultChargeGet = DEFAULT_GET_NOT_FOUND;
        defaultRefundGet = DEFAULT_GET_NOT_FOUND;
    }

    public List<RecordedRequest> requests() {
        return List.copyOf(requests);
    }

    public List<RecordedRequest> requests(String method, String path) {
        return requests.stream().filter(r -> r.method().equals(method) && r.path().equals(path)).toList();
    }

    public void enqueueChargePost(StubResponse... responses) {
        for (StubResponse r : responses) {
            postChargeQueue.add(r);
        }
    }

    public void enqueueChargeGet(StubResponse... responses) {
        for (StubResponse r : responses) {
            getChargeQueue.add(r);
        }
    }

    public void enqueueRefundPost(StubResponse... responses) {
        for (StubResponse r : responses) {
            postRefundQueue.add(r);
        }
    }

    public void enqueueRefundGet(StubResponse... responses) {
        for (StubResponse r : responses) {
            getRefundQueue.add(r);
        }
    }

    public void setDefaultChargePost(StubResponse response) {
        this.defaultChargePost = response;
    }

    public void setDefaultRefundPost(StubResponse response) {
        this.defaultRefundPost = response;
    }

    public void setDefaultChargeGet(StubResponse response) {
        this.defaultChargeGet = response;
    }

    public void setCustomHandler(Function<RecordedRequest, StubResponse> handler) {
        this.customHandler = handler;
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        RecordedRequest recorded = new RecordedRequest(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                exchange.getRequestURI().getRawQuery(),
                exchange.getRequestHeaders().getFirst("Content-Type"),
                exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                body
        );
        requests.add(recorded);
        StubResponse response = resolve(recorded);
        if (response.delayMs() > 0) {
            try {
                Thread.sleep(response.delayMs());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] out = response.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(response.status(), out.length);
        exchange.getResponseBody().write(out);
        exchange.close();
    }

    private StubResponse resolve(RecordedRequest req) {
        Function<RecordedRequest, StubResponse> handler = customHandler;
        if (handler != null) {
            StubResponse custom = handler.apply(req);
            if (custom != null) {
                return custom;
            }
        }
        if ("POST".equals(req.method()) && "/v1/charges".equals(req.path())) {
            StubResponse next = postChargeQueue.poll();
            return next != null ? next : defaultChargePost;
        }
        if ("GET".equals(req.method()) && "/v1/charges".equals(req.path())) {
            StubResponse next = getChargeQueue.poll();
            return next != null ? next : defaultChargeGet;
        }
        if ("POST".equals(req.method()) && "/v1/refunds".equals(req.path())) {
            StubResponse next = postRefundQueue.poll();
            return next != null ? next : defaultRefundPost;
        }
        if ("GET".equals(req.method()) && "/v1/refunds".equals(req.path())) {
            StubResponse next = getRefundQueue.poll();
            return next != null ? next : defaultRefundGet;
        }
        return StubResponse.json(404, "{}");
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
