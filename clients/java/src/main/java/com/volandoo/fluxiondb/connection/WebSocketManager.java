package com.volandoo.fluxiondb.connection;

import com.volandoo.fluxiondb.exceptions.FluxionDBException;
import com.volandoo.fluxiondb.exceptions.ConnectionException;
import com.volandoo.fluxiondb.exceptions.TimeoutException;
import com.volandoo.fluxiondb.json.JsonBuilder;
import com.volandoo.fluxiondb.json.JsonParser;
import com.volandoo.fluxiondb.protocol.MessageTypes;
import com.volandoo.fluxiondb.protocol.RequestIdGenerator;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * Manages WebSocket connection lifecycle, message routing, and automatic reconnection.
 */
public class WebSocketManager {

    private final HttpClient httpClient;
    private final String baseUrl;
    private final String apiKey;
    private final AtomicReference<String> connectionName;
    private final long requestTimeoutMs;
    private final ReconnectionStrategy reconnectionStrategy;

    private static final Logger LOG = Logger.getLogger(WebSocketManager.class.getName());

    // Guarded by this manager's monitor, including transitions from listener callbacks.
    private Session current;
    private boolean autoReconnect = true;
    private boolean shutdown;

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1, r -> {
        Thread t = new Thread(r, "fluxiondb-timeout-scheduler");
        t.setDaemon(true);
        return t;
    });

    public WebSocketManager(String url, String apiKey, String connectionName,
                            long requestTimeoutMs, ReconnectionStrategy reconnectionStrategy) {
        this.baseUrl = url;
        this.apiKey = apiKey;
        this.connectionName = new AtomicReference<>(connectionName);
        this.requestTimeoutMs = requestTimeoutMs;
        this.reconnectionStrategy = reconnectionStrategy;
        this.httpClient = HttpClient.newHttpClient();
    }

    /**
     * Establishes WebSocket connection and waits for authentication.
     */
    public synchronized CompletableFuture<Void> connect() {
        if (shutdown) {
            return CompletableFuture.failedFuture(new ConnectionException("Client shut down"));
        }
        if (current == null) {
            startSession(0, 0);
        }
        return current.ready.copy();
    }

    private void startSession(int attempt, long delayMs) {
        Session session = new Session(attempt);
        current = session;
        session.timer = scheduler.schedule(() -> open(session), delayMs, TimeUnit.MILLISECONDS);
    }

    private void open(Session session) {
        CompletableFuture<WebSocket> handshake;
        try {
            synchronized (this) {
                if (current != session) {
                    return;
                }
                session.timer = scheduler.schedule(() -> disconnect(session,
                        new TimeoutException("Connection timeout - no ready message received"), true),
                        10, TimeUnit.SECONDS);
                handshake = httpClient.newWebSocketBuilder()
                        .buildAsync(URI.create(buildAuthenticatedUrl()), session);
                session.handshake = handshake;
            }
        } catch (RuntimeException ex) {
            disconnect(session, new ConnectionException("Failed to create WebSocket", ex), false);
            return;
        }
        handshake.whenComplete((ws, ex) -> {
            if (ex != null) {
                disconnect(session, new ConnectionException("WebSocket handshake failed", ex), false);
            }
        });
    }

    public CompletableFuture<String> send(String type, String data) {
        Session session;
        synchronized (this) {
            if (shutdown) {
                return CompletableFuture.failedFuture(new ConnectionException("Client shut down"));
            }
            if (current == null) {
                startSession(0, 0);
            }
            session = current;
        }
        return session.ready.thenCompose(v -> send(session, type, data));
    }

    private synchronized CompletableFuture<String> send(Session session, String type, String data) {
        if (current != session) {
            return CompletableFuture.failedFuture(new ConnectionException("Connection closed"));
        }
        String id = RequestIdGenerator.generate();
        String message = new JsonBuilder().add("id", id).add("type", type).add("data", data).build();
        CompletableFuture<String> response = new CompletableFuture<>();
        session.requests.put(id, response);
        ScheduledFuture<?> timeout = scheduler.schedule(() -> {
            if (session.requests.remove(id, response)) {
                response.completeExceptionally(new TimeoutException("Request timeout after " + requestTimeoutMs + "ms"));
            }
        }, requestTimeoutMs, TimeUnit.MILLISECONDS);
        response.whenComplete((value, error) -> timeout.cancel(false));
        session.socket.sendText(message, true).whenComplete((ws, error) -> {
            if (error != null && session.requests.remove(id, response)) {
                response.completeExceptionally(new ConnectionException("Failed to send message", error));
            }
        });
        return response;
    }

    public CompletableFuture<Void> close() {
        Session session;
        synchronized (this) {
            autoReconnect = false;
            session = current;
            current = null;
            if (session == null) {
                return CompletableFuture.completedFuture(null);
            }
            session.timer.cancel(false);
        }
        session.failRequests(new ConnectionException("Client closed"));
        if (session.socket != null) {
            return session.socket.sendClose(WebSocket.NORMAL_CLOSURE, "Client closing").thenApply(ws -> null);
        }
        if (session.handshake != null) {
            session.handshake.cancel(true);
        }
        return CompletableFuture.completedFuture(null);
    }

    public void setConnectionName(String name) {
        this.connectionName.set(name);
    }

    public void shutdown() {
        synchronized (this) {
            shutdown = true;
        }
        try {
            close().join();
        } finally {
            scheduler.shutdownNow();
        }
    }

    private String buildAuthenticatedUrl() {
        try {
            StringBuilder url = new StringBuilder(baseUrl);
            url.append("?api-key=").append(URLEncoder.encode(apiKey, StandardCharsets.UTF_8.name()));

            String name = connectionName.get();
            if (name != null && !name.isEmpty()) {
                url.append("&name=").append(URLEncoder.encode(name, StandardCharsets.UTF_8.name()));
            }

            return url.toString();
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to build URL", e);
        }
    }

    private void disconnect(Session session, RuntimeException error, boolean readyTimeout) {
        synchronized (this) {
            if (current != session || (readyTimeout && session.authenticated)) {
                return;
            }
            current = null;
            session.timer.cancel(false);
            LOG.warning(error.getMessage());
            if (!shutdown && autoReconnect && (session.authenticated || session.attempt > 0)) {
                int next = session.authenticated ? 1 : session.attempt + 1;
                if (reconnectionStrategy.shouldRetry(next)) {
                    long delay = reconnectionStrategy.getDelayMs(next);
                    LOG.info("Scheduling reconnect attempt " + next + " in " + delay + " ms");
                    startSession(next, delay);
                } else {
                    LOG.warning("Reconnect limit reached after " + (next - 1) + " attempts");
                }
            }
        }
        if (readyTimeout) {
            if (session.socket != null) {
                session.socket.abort();
            } else if (session.handshake != null) {
                session.handshake.cancel(true);
            }
        }
        session.failRequests(error);
    }

    private class Session implements WebSocket.Listener {
        final int attempt;
        final CompletableFuture<Void> ready = new CompletableFuture<>();
        final ConcurrentHashMap<String, CompletableFuture<String>> requests = new ConcurrentHashMap<>();
        final StringBuilder messageBuffer = new StringBuilder();
        ScheduledFuture<?> timer;
        CompletableFuture<WebSocket> handshake;
        WebSocket socket;
        boolean authenticated;

        Session(int attempt) {
            this.attempt = attempt;
        }

        void failRequests(RuntimeException error) {
            ready.completeExceptionally(error);
            requests.forEach((id, request) -> request.completeExceptionally(error));
            requests.clear();
        }

        @Override
        public void onOpen(WebSocket ws) {
            synchronized (WebSocketManager.this) {
                if (current != this) {
                    ws.abort();
                    return;
                }
                socket = ws;
            }
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            messageBuffer.append(data);
            if (last) {
                String message = messageBuffer.toString();
                messageBuffer.setLength(0);
                try {
                    handleMessage(message);
                } catch (RuntimeException ex) {
                    LOG.warning("Error handling WebSocket message: " + ex.getMessage());
                }
            }
            ws.request(1);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            disconnect(this, new ConnectionException("WebSocket closed (" + statusCode + "): " + reason), false);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            disconnect(this, new ConnectionException("WebSocket error: " + error.getClass().getSimpleName(), error), false);
        }

        private void handleMessage(String message) {
            Map<String, Object> parsed = JsonParser.parseObject(message);
            if (MessageTypes.READY.equals(JsonParser.getString(parsed, "type"))) {
                synchronized (WebSocketManager.this) {
                    if (current != this || authenticated) {
                        return;
                    }
                    authenticated = true;
                    timer.cancel(false);
                    if (attempt > 0) {
                        LOG.info("WebSocket reconnected on attempt " + attempt);
                    }
                }
                ready.complete(null);
                return;
            }
            String id = JsonParser.getString(parsed, "id");
            if (id != null) {
                CompletableFuture<String> response = requests.remove(id);
                if (response != null) {
                    String error = JsonParser.getString(parsed, "error");
                    if (error == null) {
                        response.complete(message);
                    } else {
                        response.completeExceptionally(new FluxionDBException("Server error: " + error));
                    }
                }
            }
        }
    }
}
