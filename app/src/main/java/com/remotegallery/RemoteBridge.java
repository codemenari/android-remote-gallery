package com.remotegallery;

import android.util.Log;

import org.json.JSONObject;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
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
        if (this.url.isEmpty()) {
            // A truncated preference file could leave baseUrl empty. Stay inert
            // instead of letting OkHttp throw from "/ws" on the main thread.
            this.closed = true;
            Log.d("RemoteGallery", "Relay base URL kosong, tidak membuka socket");
            return;
        }
        open();
    }

    public static RemoteBridge open(String baseUrl, String role, String token, Listener listener) {
        return new RemoteBridge(baseUrl, role, token, listener);
    }

    private static String toWebSocketUrl(String baseUrl) {
        String value = baseUrl == null ? "" : baseUrl.trim();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        if (!value.startsWith("https://") && !value.startsWith("http://")) return "";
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
                    webSocket.send(auth.toString());
                } catch (Exception ignored) {
                    // Socket closed between open and auth.
                }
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
        try {
            listener.onState("offline");
        } catch (Exception ignored) {
            // Listener must never crash the socket thread.
        }
        if (!closed) {
            try {
                worker.execute(() -> {
                    try {
                        Thread.sleep(Math.min(1000L + attempt * 1000L, 15000L));
                    } catch (InterruptedException ignored) {
                        return;
                    }
                    attempt++;
                    if (!closed) open();
                });
            } catch (RejectedExecutionException ignored) {
                // Bridge is shutting down.
            }
        }
    }

    private void handle(JSONObject message) {
        String type = message.optString("type");
        if ("error".equals(type)) {
            Log.d("RemoteGallery", "Relay error: " + message.optString("error"));
        }
        if ("authOk".equals(type)) {
            attempt = 0;
            try {
                listener.onState("online");
            } catch (Exception ignored) {
                // Listener must never crash the socket thread.
            }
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
        try {
            listener.onMessage(message);
        } catch (Exception ignored) {
            // Listener failures must not kill the websocket thread.
        }
    }

    public synchronized void send(JSONObject message) {
        try {
            WebSocket current = socket;
            if (current != null) current.send(message.toString());
        } catch (Exception error) {
            Log.d("RemoteGallery", "Relay send gagal: " + error.getMessage());
        }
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
        try {
            worker.execute(this::open);
        } catch (RejectedExecutionException ignored) {
            // Bridge is shutting down.
        }
    }

    public void close() {
        closed = true;
        WebSocket current = socket;
        socket = null;
        try {
            if (current != null) current.close(1000, "closed");
        } catch (Exception ignored) {
            // Already closed.
        }
        worker.shutdownNow();
    }
}
