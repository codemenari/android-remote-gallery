package com.remotegallery;

import android.util.Log;

import org.json.JSONObject;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * WebSocket client for the session relay. The owner answers list/thumb/file
 * requests; the viewer sends them. No image is stored on the server.
 */
public final class RemoteBridge {

    public interface Listener {
        void onState(String state);

        void onMessage(JSONObject message);
    }

    public interface Reply {
        void on(JSONObject message);
    }

    private final String role;
    private final String token;
    private final Listener listener;
    private final OkHttpClient client;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, Reply> pending = new ConcurrentHashMap<>();
    private final String url;

    private WebSocket socket;
    private volatile boolean closed;
    private int attempt;

    private RemoteBridge(String baseUrl, String role, String token, Listener listener) {
        this.role = role;
        this.token = token;
        this.listener = listener;
        this.url = toWebSocketUrl(baseUrl);
        this.client = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .pingInterval(30, TimeUnit.SECONDS)
                .build();
        open();
    }

    public static RemoteBridge open(String baseUrl, String role, String token, Listener listener) {
        return new RemoteBridge(baseUrl, role, token, listener);
    }

    private static String toWebSocketUrl(String baseUrl) {
        String value = baseUrl == null ? "" : baseUrl.trim();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        value = value.replaceFirst("^https://", "wss://").replaceFirst("^http://", "ws://");
        Log.d("WebSocket", value + "/ws");
        return value + "/ws";
    }

    private void open() {
        Request request = new Request.Builder().url(url).build();
        client.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                Log.d("RemoteGallery", "Relay socket opened");
                if (closed) {
                    webSocket.close(1000, "closed");
                    return;
                }
                socket = webSocket;
                JSONObject auth = new JSONObject();
                try {
                    auth.put("type", "auth").put("token", token).put("role", role);
                } catch (Exception ignored) {
                    // Cannot happen with a string value.
                }
                webSocket.send(auth.toString());
            }

            @Override
            public void onMessage(WebSocket webSocket, String text) {
                try {
                    handle(new JSONObject(text));
                } catch (Exception ignored) {
                    // Ignore malformed frames.
                }
            }

            @Override
            public void onClosing(WebSocket webSocket, int code, String reason) {
                webSocket.close(1000, null);
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                lost(webSocket);
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable error, Response response) {
                Log.d("RemoteGallery", "Relay failure: " + error.getMessage());
                lost(webSocket);
            }
        });
    }

    private void lost(WebSocket webSocket) {
        if (socket == webSocket) socket = null;
        listener.onState("offline");
        if (!closed) {
            worker.execute(() -> {
                try {
                    Thread.sleep(Math.min(1000L + attempt * 1000L, 15000L));
                } catch (InterruptedException ignored) {
                    return;
                }
                attempt++;
                if (!closed) open();
            });
        }
    }

    private void handle(JSONObject message) {
        String type = message.optString("type");
        if ("error".equals(type)) {
            Log.d("RemoteGallery", "Relay error: " + message.optString("error"));
        }
        if ("authOk".equals(type)) {
            attempt = 0;
            listener.onState("online");
            return;
        }
        String id = message.optString("id");
        if (!id.isEmpty()) {
            Reply reply = pending.get(id);
            if (reply != null) {
                pending.remove(id);
                reply.on(message);
                return;
            }
        }
        listener.onMessage(message);
    }

    public synchronized void send(JSONObject message) {
        WebSocket current = socket;
        if (current != null) current.send(message.toString());
    }

    public void request(String type, String fileId, Reply reply) {
        String id = UUID.randomUUID().toString();
        pending.put(id, reply);
        JSONObject message = new JSONObject();
        try {
            message.put("type", type).put("id", id);
            if (fileId != null) message.put("fileId", fileId);
        } catch (Exception ignored) {
            // Cannot happen with string values.
        }
        send(message);
    }

    public boolean isOnline() {
        return socket != null;
    }

    /** Force a fresh socket, e.g. after the screen turns on or Doze ends. */
    public synchronized void reconnect() {
        if (closed) return;
        WebSocket current = socket;
        socket = null;
        attempt = 0;
        if (current != null) current.close(1000, "reconnect");
        worker.execute(this::open);
    }

    public void close() {
        closed = true;
        WebSocket current = socket;
        socket = null;
        if (current != null) current.close(1000, "closed");
        worker.shutdownNow();
    }
}
