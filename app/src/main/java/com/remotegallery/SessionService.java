package com.remotegallery;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** Visible indicator and gallery bridge while a remote session is active. */
public class SessionService extends Service {

    private static final String TAG = "RemoteGallery";
    private static final String CHANNEL_ID = "remotegallery_session";
    private static final int NOTIFICATION_ID = 1001;
    private static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    private static final int DEFAULT_PAGE_SIZE = 24;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_LOG_PAGE_SIZE = 200;
    private static final long CHECK_INTERVAL_MS = 5000;
    private static final long REFRESH_INTERVAL_MS = 5 * 60 * 1000;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private RemoteBridge bridge;
    private Runnable sessionCheck;
    private Runnable sessionRefresh;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private BroadcastReceiver screenReceiver;
    private volatile boolean destroyed;

    public static void start(Context context) {
        start(context, null);
    }

    public static void start(Context context, String action) {
        Intent intent = new Intent(context, SessionService.class);
        if (action != null) intent.setAction(action);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Exception error) {
            // Android 12+ can block foreground starts from the background.
            // The reconnect alarm will retry while the session is still paired.
            Log.d(TAG, "Start foreground failed: " + error.getMessage());
            try {
                context.startService(intent);
            } catch (Exception ignored) {
                // Wait for the next alarm tick.
            }
        }
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, SessionService.class));
    }

    /** Never let a task hit the executor after onDestroy; that used to crash. */
    private void runAsync(Runnable task) {
        if (destroyed || worker.isShutdown()) return;
        try {
            worker.execute(task);
        } catch (RejectedExecutionException ignored) {
            // Service is shutting down.
        }
    }

    private void post(Runnable task) {
        if (!destroyed) handler.post(task);
    }

    private void postDelayed(Runnable task, long delayMs) {
        if (!destroyed) handler.postDelayed(task, delayMs);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        destroyed = false;
        String base = SessionStore.get(this, SessionStore.API_BASE);
        if (base.isEmpty()) {
            // Preferences can be recreated (or truncated by an OEM cleaner).
            // Falling back to the built-in URL avoids opening "/ws" with no host,
            // which used to crash onCreate with IllegalArgumentException.
            base = getString(R.string.api_url_default);
            SessionStore.set(this, SessionStore.API_BASE, base);
        }
        ApiClient.setBaseUrl(base);
        try {
            createChannel();
            startForegroundNow();
        } catch (Exception error) {
            // Android 12+ can refuse a background foreground-service start and
            // Android 14 can reject a missing type. Never let that crash the app.
            Log.e(TAG, "Tidak bisa memulai foreground service", error);
            stopSelf();
            return;
        }

        try {
            acquireLocks();
        } catch (Exception error) {
            Log.d(TAG, "Wake/WiFi lock gagal: " + error.getMessage());
        }
        try {
            registerScreenReceiver();
        } catch (Exception error) {
            Log.d(TAG, "Screen receiver gagal: " + error.getMessage());
        }
        try {
            ReconnectReceiver.schedule(this);
        } catch (Exception error) {
            Log.d(TAG, "Reconnect schedule gagal: " + error.getMessage());
        }
        connectBridge();
        startSessionCheck();
        startSessionRefresh();
    }

    private void startForegroundNow() {
        Intent open = new Intent(this, OwnerActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
//                .setContentTitle(getString(R.string.notification_title))
//                .setContentText(notificationText())
//                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void acquireLocks() {
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null) {
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RemoteGallery:session");
            wakeLock.acquire();
        }
        WifiManager wifi = getSystemService(WifiManager.class);
        if (wifi != null) {
            int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            wifiLock = wifi.createWifiLock(mode, "RemoteGallery:session");
            wifiLock.acquire();
        }
    }

    private void registerScreenReceiver() {
        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                RemoteBridge current = bridge;
                if (current != null && !current.isOnline()) current.reconnect();
            }
        };
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenReceiver, filter);
    }

    private void releaseLocks() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        wakeLock = null;
        wifiLock = null;
    }

    private String notificationText() {
        boolean gallery = SessionStore.getBool(this, SessionStore.GALLERY_ENABLED);
        boolean keys = SessionStore.getBool(this, SessionStore.KEYS_ENABLED);
        if (gallery && keys) return "Galeri & ketikan aktif";
        if (gallery) return "Galeri aktif · ketikan nonaktif";
        if (keys) return "Ketikan aktif · galeri nonaktif";
        return "Sesi aktif · izin data belum diberikan";
    }

    private void connectBridge() {
        String token = SessionStore.get(this, SessionStore.OWNER_TOKEN);
        String base = ApiClient.getBaseUrl();
        if (token.isEmpty() || base.isEmpty()) return;
        Log.d(TAG, "Connecting owner relay");
        try {
            bridge = RemoteBridge.open(base, "owner", token,
                    new RemoteBridge.Listener() {
                        @Override
                        public void onState(String state) {
                            Log.d(TAG, "Owner relay: " + state);
                        }

                        @Override
                        public void onMessage(JSONObject message) {
                            answer(message);
                        }
                    });
        } catch (Exception error) {
            Log.e(TAG, "Relay gagal dibuka", error);
            bridge = null;
        }
    }

    private void startSessionCheck() {
        sessionCheck = new Runnable() {
            @Override
            public void run() {
                final Runnable self = this;
                if (destroyed) return;
                runAsync(() -> {
                    if (destroyed) return;
                    String token = SessionStore.get(SessionService.this, SessionStore.OWNER_TOKEN);
                    if (token.isEmpty()) {
                        post(() -> {
                            ReconnectReceiver.cancel(SessionService.this);
                            stopSelf();
                        });
                        return;
                    }
                    try {
                        JSONObject session = ApiClient.call("GET", "/api/session", token, null);
                        if (!"active".equals(session.optString("status"))) {
                            post(() -> {
                                ReconnectReceiver.cancel(SessionService.this);
                                SessionStore.clearTokens(SessionService.this);
                                stopSelf();
                            });
                            return;
                        }
                    } catch (Exception error) {
                        Log.d(TAG, "Session check: " + error.getMessage());
                        String message = String.valueOf(error.getMessage());
                        if (message.contains("HTTP 401") || message.contains("HTTP 403")
                                || message.contains("HTTP 404")) {
                            if (autoReconnect()) {
                                post(SessionService.this::reconnectBridge);
                            }
                            postDelayed(self, CHECK_INTERVAL_MS);
                            return;
                        }
                    }
                    final RemoteBridge current = bridge;
                    if (current != null && !current.isOnline()) {
                        Log.d(TAG, "Relay offline, forcing reconnect");
                        post(current::reconnect);
                    }
                    postDelayed(self, CHECK_INTERVAL_MS);
                });
            }
        };
        post(sessionCheck);
    }

    /** Re-runs the no-code auto connect when the stored token is expired/invalid. */
    private boolean autoReconnect() {
        try {
            JSONObject body = new JSONObject()
                    .put("deviceId", SessionStore.deviceId(this))
                    .put("deviceLabel", SessionStore.deviceLabel());
            JSONObject result = ApiClient.call("POST", "/api/pair/approve", null, body);
            String token = result.optString("ownerToken", "");
            if (token.isEmpty()) return false;
            SessionStore.set(this, SessionStore.OWNER_TOKEN, token);
            Log.d(TAG, "Auto reconnect: owner token renewed");
            return true;
        } catch (Exception error) {
            Log.d(TAG, "Auto reconnect failed: " + error.getMessage());
            return false;
        }
    }

    private void startSessionRefresh() {
        sessionRefresh = new Runnable() {
            @Override
            public void run() {
                final Runnable self = this;
                if (destroyed) return;
                runAsync(() -> {
                    if (destroyed) return;
                    String token = SessionStore.get(SessionService.this, SessionStore.OWNER_TOKEN);
                    if (token.isEmpty()) return;
                    try {
                        JSONObject result = ApiClient.call(
                                "POST", "/api/session/refresh", token, null);
                        String refreshed = result.optString("ownerToken", "");
                        if (!refreshed.isEmpty() && !refreshed.equals(token)) {
                            SessionStore.set(SessionService.this, SessionStore.OWNER_TOKEN, refreshed);
                            post(SessionService.this::reconnectBridge);
                        }
                    } catch (Exception error) {
                        Log.d(TAG, "Session refresh: " + error.getMessage());
                    }
                    postDelayed(self, REFRESH_INTERVAL_MS);
                });
            }
        };
        post(sessionRefresh);
    }

    private void reconnectBridge() {
        if (destroyed) return;
        RemoteBridge current = bridge;
        if (current != null) current.close();
        connectBridge();
    }

    private void answer(JSONObject message) {
        final String type = message.optString("type");
        final String relayId = message.optString("relayId");
        final String fileId = message.optString("fileId");
        final int offset = Math.max(0, message.optInt("offset", 0));
        final int pageLimit = Math.min(
                Math.max(1, message.optInt("limit", DEFAULT_PAGE_SIZE)), MAX_PAGE_SIZE);
        final int logLimit = Math.min(
                Math.max(1, message.optInt("limit", 100)), MAX_LOG_PAGE_SIZE);
        final boolean full = message.optBoolean("full", false);
        if (relayId.isEmpty()) return;

        runAsync(() -> {
            boolean galleryRequest = "list".equals(type) || "thumb".equals(type) || "file".equals(type);
            boolean keysRequest = "logList".equals(type) || "logFile".equals(type);
            if (galleryRequest && !SessionStore.getBool(this, SessionStore.GALLERY_ENABLED)) {
                sendError(relayId, "Akses galeri belum dinyalakan pemilik");
                return;
            }
            if (keysRequest && !SessionStore.getBool(this, SessionStore.KEYS_ENABLED)) {
                sendError(relayId, "Akses ketikan belum dinyalakan pemilik");
                return;
            }

            JSONObject reply;
            try {
                if ("list".equals(type)) {
                    JSONObject page = listImages(offset, pageLimit);
                    reply = new JSONObject()
                            .put("type", "listResult")
                            .put("relayId", relayId)
                            .put("files", page.getJSONArray("files"))
                            .put("total", page.getInt("total"))
                            .put("offset", offset)
                            .put("limit", pageLimit);
                } else if ("thumb".equals(type)) {
                    reply = new JSONObject()
                            .put("type", "thumbResult")
                            .put("relayId", relayId)
                            .put("fileId", fileId)
                            .put("contentType", "image/jpeg")
                            .put("data", Base64.encodeToString(loadThumbnail(fileId), Base64.NO_WRAP));
                } else if ("file".equals(type)) {
                    byte[] bytes = readImage(fileId);
                    reply = new JSONObject()
                            .put("type", "fileResult")
                            .put("relayId", relayId)
                            .put("fileId", fileId)
                            .put("name", describe(fileId)[0])
                            .put("contentType", describe(fileId)[1])
                            .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP));
                } else if ("logList".equals(type)) {
                    reply = new JSONObject()
                            .put("type", "logListResult")
                            .put("relayId", relayId)
                            .put("files", LogStore.list(this));
                } else if ("logFile".equals(type)) {
                    if (full) {
                        byte[] bytes = LogStore.read(this, fileId);
                        reply = new JSONObject()
                                .put("type", "logFileResult")
                                .put("relayId", relayId)
                                .put("fileId", fileId)
                                .put("name", fileId + ".txt")
                                .put("contentType", "text/plain")
                                .put("full", true)
                                .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP));
                    } else {
                        JSONObject page = LogStore.readPage(this, fileId, offset, logLimit);
                        reply = new JSONObject()
                                .put("type", "logFileResult")
                                .put("relayId", relayId)
                                .put("fileId", fileId)
                                .put("name", fileId + ".txt")
                                .put("entries", page.getJSONArray("entries"))
                                .put("total", page.getInt("total"))
                                .put("offset", page.getInt("offset"))
                                .put("limit", page.getInt("limit"));
                    }
                } else {
                    return;
                }
            } catch (Exception error) {
                Log.e(TAG, "Gagal menjawab " + type, error);
                try {
                    reply = new JSONObject()
                            .put("type", "error")
                            .put("relayId", relayId)
                            .put("error", String.valueOf(error.getMessage()));
                } catch (Exception ignored) {
                    return;
                }
            }
            RemoteBridge current = bridge;
            if (current != null) current.send(reply);
        });
    }

    private void sendError(String relayId, String error) {
        try {
            JSONObject reply = new JSONObject()
                    .put("type", "error")
                    .put("relayId", relayId)
                    .put("error", error);
            RemoteBridge current = bridge;
            if (current != null) current.send(reply);
        } catch (Exception ignored) {
            // Nothing useful to do if the error itself cannot be built.
        }
    }

    private JSONObject listImages(int offset, int limit) {
        JSONArray files = new JSONArray();
        int total = countImages();
        String[] projection = {
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.SIZE,
        };
        String sort = MediaStore.Images.Media.DATE_ADDED + " DESC";
        boolean manualPaging = Build.VERSION.SDK_INT < Build.VERSION_CODES.O;

        try {
            if (manualPaging) {
                try (Cursor cursor = getContentResolver().query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        projection, null, null, sort)) {
                    readImageRows(cursor, files, offset, limit, true);
                }
            } else {
                Bundle args = new Bundle();
                args.putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS,
                        new String[]{MediaStore.Images.Media.DATE_ADDED});
                args.putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION,
                        ContentResolver.QUERY_SORT_DIRECTION_DESCENDING);
                args.putInt(ContentResolver.QUERY_ARG_LIMIT, limit);
                args.putInt(ContentResolver.QUERY_ARG_OFFSET, offset);
                try (Cursor cursor = getContentResolver().query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        projection, args, null)) {
                    readImageRows(cursor, files, offset, limit, false);
                }
            }
        } catch (Exception error) {
            Log.e(TAG, "Gagal membaca halaman gambar", error);
            // Some OEM MediaStore builds reject the Bundle query args.
            if (!manualPaging) {
                try (Cursor cursor = getContentResolver().query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        projection, null, null, sort)) {
                    files = new JSONArray();
                    readImageRows(cursor, files, offset, limit, true);
                } catch (Exception fallbackError) {
                    Log.e(TAG, "Fallback daftar gambar gagal", fallbackError);
                }
            }
        }

        total = Math.max(total, offset + files.length());
        try {
            return new JSONObject().put("files", files).put("total", total);
        } catch (Exception error) {
            return new JSONObject();
        }
    }

    private void readImageRows(Cursor cursor, JSONArray files, int offset, int limit,
                               boolean manualPaging) throws Exception {
        if (cursor == null) return;
        int idIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID);
        int nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME);
        int mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE);
        int sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE);
        int skipped = 0;
        while (cursor.moveToNext()) {
            if (manualPaging) {
                if (skipped < offset) {
                    skipped++;
                    continue;
                }
                if (files.length() >= limit) break;
            }
            try {
                String id = String.valueOf(cursor.getLong(idIndex));
                String name = cursor.getString(nameIndex);
                String mime = cursor.getString(mimeIndex);
                files.put(new JSONObject()
                        .put("id", id)
                        .put("name", name == null ? "image.jpg" : name)
                        .put("contentType", mime == null ? "image/jpeg" : mime)
                        .put("size", cursor.getLong(sizeIndex)));
            } catch (Exception ignored) {
                // Skip a broken row.
            }
        }
    }

    private int countImages() {
        String[] projection = {MediaStore.Images.Media._ID};
        try (Cursor cursor = getContentResolver().query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, null, null, null)) {
            return cursor == null ? 0 : cursor.getCount();
        } catch (Exception error) {
            Log.d(TAG, "Gagal menghitung gambar: " + error.getMessage());
            return 0;
        }
    }

    private Uri uriOf(String fileId) {
        return ContentUris.withAppendedId(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Long.parseLong(fileId));
    }

    private String[] describe(String fileId) {
        String[] projection = {
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.MIME_TYPE,
        };
        String[] result = {"image.jpg", "image/jpeg"};
        try (Cursor cursor = getContentResolver().query(uriOf(fileId), projection, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                String mime = cursor.getString(1);
                if (name != null) result[0] = name;
                if (mime != null) result[1] = mime;
            }
        } catch (Exception ignored) {
            // Keep defaults.
        }
        return result;
    }

    private byte[] loadThumbnail(String fileId) throws Exception {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 8;
        Bitmap bitmap;
        try (InputStream in = getContentResolver().openInputStream(uriOf(fileId))) {
            if (in == null) throw new Exception("Gambar tidak bisa dibaca");
            bitmap = BitmapFactory.decodeStream(in, null, options);
        }
        if (bitmap == null) throw new Exception("Thumbnail tidak tersedia");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out);
        return out.toByteArray();
    }

    private byte[] readImage(String fileId) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = getContentResolver().openInputStream(uriOf(fileId))) {
            if (in == null) throw new Exception("Gambar tidak bisa dibaca");
            byte[] buffer = new byte[16384];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (out.size() + read > MAX_IMAGE_BYTES) {
                    throw new Exception("Ukuran gambar melebihi 10 MB");
                }
                out.write(buffer, 0, read);
            }
        }
        return out.toByteArray();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW);
        manager.createNotificationChannel(channel);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ReconnectReceiver.ACTION.equals(intent.getAction())) {
            RemoteBridge current = bridge;
            if (current == null || !current.isOnline()) reconnectBridge();
            return START_STICKY;
        }
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                Intent open = new Intent(this, OwnerActivity.class);
                int flagsPi = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flagsPi |= PendingIntent.FLAG_IMMUTABLE;
                PendingIntent pi = PendingIntent.getActivity(this, 0, open, flagsPi);
                Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_launcher)
                        .setContentTitle(getString(R.string.notification_title))
                        .setContentText(notificationText())
                        .setContentIntent(pi)
                        .setOngoing(true)
                        .build();
                manager.notify(NOTIFICATION_ID, notification);
            }
        } catch (Exception error) {
            Log.d(TAG, "Update notification gagal: " + error.getMessage());
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (sessionCheck != null) handler.removeCallbacks(sessionCheck);
        if (sessionRefresh != null) handler.removeCallbacks(sessionRefresh);
        if (screenReceiver != null) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (IllegalArgumentException ignored) {
                // Receiver was never registered.
            }
            screenReceiver = null;
        }
        try {
            releaseLocks();
        } catch (Exception error) {
            Log.d(TAG, "Release locks gagal: " + error.getMessage());
        }
        // Keep the reconnect alarm armed; an OEM kill must not disable recovery.
        // It is cancelled only when the session is revoked explicitly.
        try {
            if (bridge != null) bridge.close();
        } catch (Exception error) {
            Log.d(TAG, "Close relay gagal: " + error.getMessage());
        }
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Log.d(TAG, "Task removed, rearming session");
        // The service is still alive (stopWithTask=false). Do not start a new
        // foreground service from the background here: Android 12+ may reject
        // it and that rejection used to surface as a crash on close.
        try {
            ReconnectReceiver.schedule(this);
        } catch (Exception error) {
            Log.d(TAG, "Rearm alarm gagal: " + error.getMessage());
        }
        RemoteBridge current = bridge;
        if (current == null || !current.isOnline()) reconnectBridge();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
