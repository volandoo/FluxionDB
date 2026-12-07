package com.volandoo.fluxiondb.connection;

import com.volandoo.fluxiondb.FluxionDBClient;
import com.volandoo.fluxiondb.FluxionDBClientBuilder;
import com.volandoo.fluxiondb.exceptions.ConnectionException;
import com.volandoo.fluxiondb.exceptions.TimeoutException;

import com.volandoo.fluxiondb.json.JsonParser;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Standalone loopback regression test. Run with the Java client JAR on the classpath. */
public class ReconnectTest {
    public static void main(String[] args) throws Exception {
        retryFromReadyTimeout();
        overlappingClose();
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
             FluxionDBClient client = new FluxionDBClientBuilder()
                     .url("ws://127.0.0.1:" + server.getLocalPort())
                     .apiKey("test").maxReconnectAttempts(2).reconnectInterval(100).build()) {
            server.setSoTimeout(5000);
            CompletableFuture<Void> initial = client.connect();
            try (Socket first = upgrade(server)) {
                ready(first);
                initial.get(2, TimeUnit.SECONDS);
                CompletableFuture<?> pending = client.fetchCollections();
                first.setSoTimeout(2000);
                if (first.getInputStream().read() == -1) {
                    throw new AssertionError("Expected an application request");
                }
                first.close();
                try {
                    pending.get(2, TimeUnit.SECONDS);
                    throw new AssertionError("Pending request survived disconnect");
                } catch (ExecutionException expected) {
                    if (!(expected.getCause() instanceof ConnectionException)) {
                        throw expected;
                    }
                }
            }

            // Reject the first background retry. Accept the last configured attempt.
            reject(server);
            try (Socket recovered = upgrade(server)) {
                CompletableFuture<Void> connecting = client.connect();
                if (connecting.isDone()) {
                    throw new AssertionError("Connection reported ready before authentication");
                }
                ready(recovered);
                connecting.get(2, TimeUnit.SECONDS);
                CompletableFuture<List<String>> collections = client.fetchCollections();
                String request = readText(recovered);
                String id = JsonParser.getString(JsonParser.parseObject(request), "id");
                sendText(recovered, "{\"id\":\"" + id + "\",\"collections\":[\"sample\"]}");
                if (!List.of("sample").equals(collections.get(2, TimeUnit.SECONDS))) {
                    throw new AssertionError("Unexpected response after reconnect");
                }
            }

            // Recovery resets the budget. A close before ready also consumes an attempt.
            try (Socket earlyClose = upgrade(server)) {
                earlyClose.getOutputStream().write(new byte[]{(byte) 0x88, 2, 3, (byte) 0xe9});
            }
            reject(server);
            expectNoRetry(server);

            // An explicit connection can still succeed after the retry budget is spent.
            CompletableFuture<Void> explicit = client.connect();
            try (Socket last = upgrade(server)) {
                ready(last);
                explicit.get(2, TimeUnit.SECONDS);
                client.closeAsync().get(2, TimeUnit.SECONDS);
            }
            expectNoRetry(server);
        }
    }

    private static void retryFromReadyTimeout() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
             FluxionDBClient client = new FluxionDBClientBuilder()
                     .url("ws://127.0.0.1:" + server.getLocalPort()).apiKey("test").build()) {
            server.setSoTimeout(15000);
            CompletableFuture<Void> retry = client.connect().exceptionally(error -> {
                if (!(error.getCause() instanceof TimeoutException)) {
                    throw new AssertionError("Expected the ready deadline to expire", error);
                }
                return client.connect().join();
            });
            try (Socket silent = upgrade(server); Socket recovered = upgrade(server)) {
                ready(recovered);
                retry.get(2, TimeUnit.SECONDS);
                client.closeAsync().get(2, TimeUnit.SECONDS);
            }
        }
    }

    private static void overlappingClose() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            CompletableFuture<WebSocket> frame = new CompletableFuture<>();
            WebSocketManager manager = new WebSocketManager("ws://127.0.0.1:" + server.getLocalPort(),
                    "test", null, 2000, new ReconnectionStrategy(0, 0)) {
                @Override
                CompletableFuture<WebSocket> sendClose(WebSocket socket) {
                    return frame;
                }
            };
            CompletableFuture<Void> connected = manager.connect();
            try (Socket socket = upgrade(server)) {
                ready(socket);
                connected.get(2, TimeUnit.SECONDS);
                CompletableFuture<Void> first = manager.close();
                CompletableFuture<Void> second = manager.close();
                if (second.isDone()) {
                    throw new AssertionError("Overlapping close completed before the send");
                }
                ConnectionException failure = new ConnectionException("close send failed");
                frame.completeExceptionally(failure);
                for (CompletableFuture<Void> close : List.of(first, second)) {
                    try {
                        close.get(2, TimeUnit.SECONDS);
                        throw new AssertionError("Expected close send failure");
                    } catch (ExecutionException expected) {
                        if (expected.getCause() != failure) {
                            throw expected;
                        }
                    }
                }
            } finally {
                frame.complete(null);
                manager.shutdown();
            }
        }
    }

    private static void expectNoRetry(ServerSocket server) throws Exception {
        server.setSoTimeout(750);
        try (Socket unexpected = server.accept()) {
            throw new AssertionError("Unexpected reconnect");
        } catch (SocketTimeoutException expected) {
            server.setSoTimeout(5000);
        }
    }

    private static void reject(ServerSocket server) throws Exception {
        try (Socket socket = server.accept()) {
            readKey(socket);
            write(socket, "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
        }
    }

    private static Socket upgrade(ServerSocket server) throws Exception {
        Socket socket = server.accept();
        String key = readKey(socket);
        byte[] digest = MessageDigest.getInstance("SHA-1").digest(
                (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
        write(socket, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + Base64.getEncoder().encodeToString(digest) + "\r\n\r\n");
        return socket;
    }

    private static String readKey(Socket socket) throws Exception {
        socket.setSoTimeout(2000);
        BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        String key = null;
        String line;
        while ((line = reader.readLine()) != null && !line.isEmpty()) {
            if (line.regionMatches(true, 0, "Sec-WebSocket-Key:", 0, 18)) {
                key = line.substring(18).trim();
            }
        }
        if (key == null) {
            throw new AssertionError("Missing WebSocket key");
        }
        return key;
    }

    private static void ready(Socket socket) throws Exception {
        sendText(socket, "{\"type\":\"ready\"}");
    }

    private static String readText(Socket socket) throws Exception {
        DataInputStream input = new DataInputStream(socket.getInputStream());
        int opcode = input.readUnsignedByte();
        int length = input.readUnsignedByte();
        if (opcode != 0x81 || length < 128 || length >= 254) {
            throw new AssertionError("Expected a single short masked text frame");
        }
        byte[] mask = input.readNBytes(4);
        byte[] payload = new byte[length - 128];
        input.readFully(payload);
        for (int i = 0; i < payload.length; i++) {
            payload[i] ^= mask[i % 4];
        }
        return new String(payload, StandardCharsets.UTF_8);
    }

    private static void sendText(Socket socket, String message) throws Exception {
        socket.getOutputStream().write(new byte[]{(byte) 0x81, (byte) message.length()});
        write(socket, message);
    }

    private static void write(Socket socket, String text) throws Exception {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.US_ASCII));
    }
}
