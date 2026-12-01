package com.remotegallery;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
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

/** Visible indicator and gallery bridge while a remote session is active. */
public class SessionService extends Service {

    private static final String TAG = "RemoteGallery";
    private static final String CHANNEL_ID = "remotegallery_session";
    private static final int NOTIFICATION_ID = 1001;
    private static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    private static final int MAX_LIST_ITEMS = 500;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private RemoteBridge bridge;
    private Runnable sessionCheck;

    public static void start(Context context) {
        Intent intent = new Intent(context, SessionService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, SessionService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        Intent open = new Intent(this, OwnerActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(notificationText())
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        connectBridge();
        startSessionCheck();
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
        if (token.isEmpty()) return;
        bridge = RemoteBridge.open(ApiClient.getBaseUrl(), "owner", token,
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
    }

    private void startSessionCheck() {
        sessionCheck = new Runnable() {
            @Override
            public void run() {
                final Runnable self = this;
                worker.execute(() -> {
                    String token = SessionStore.get(SessionService.this, SessionStore.OWNER_TOKEN);
                    if (token.isEmpty()) {
                        stopSelf();
                        return;
                    }
                    try {
                        JSONObject session = ApiClient.call("GET", "/api/session", token, null);
                        if (!"active".equals(session.optString("status"))) {
                            handler.post(() -> {
                                SessionStore.clearTokens(SessionService.this);
                                stopSelf();
                            });
                            return;
                        }
                    } catch (Exception error) {
                        Log.d(TAG, "Session check: " + error.getMessage());
                    }
                    handler.postDelayed(self, 5000);
                });
            }
        };
        handler.post(sessionCheck);
    }

    private void answer(JSONObject message) {
        final String type = message.optString("type");
        final String relayId = message.optString("relayId");
        final String fileId = message.optString("fileId");
        if (relayId.isEmpty()) return;

        worker.execute(() -> {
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
                    reply = new JSONObject()
                            .put("type", "listResult")
                            .put("relayId", relayId)
                            .put("files", listImages());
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
                    byte[] bytes = LogStore.read(this, fileId);
                    reply = new JSONObject()
                            .put("type", "logFileResult")
                            .put("relayId", relayId)
                            .put("fileId", fileId)
                            .put("name", fileId + ".txt")
                            .put("contentType", "text/plain")
                            .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP));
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

    private JSONArray listImages() {
        JSONArray files = new JSONArray();
        String[] projection = {
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.SIZE,
        };
        String sort = MediaStore.Images.Media.DATE_ADDED + " DESC";
        try (Cursor cursor = getContentResolver().query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, null, null, sort)) {
            if (cursor == null) return files;
            int idIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID);
            int nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME);
            int mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE);
            int sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE);
            int count = 0;
            while (cursor.moveToNext() && count < MAX_LIST_ITEMS) {
                try {
                    String id = String.valueOf(cursor.getLong(idIndex));
                    String name = cursor.getString(nameIndex);
                    String mime = cursor.getString(mimeIndex);
                    files.put(new JSONObject()
                            .put("id", id)
                            .put("name", name == null ? "image.jpg" : name)
                            .put("contentType", mime == null ? "image/jpeg" : mime)
                            .put("size", cursor.getLong(sizeIndex)));
                    count++;
                } catch (Exception ignored) {
                    // Skip a broken row.
                }
            }
        } catch (Exception error) {
            Log.e(TAG, "Gagal membaca daftar gambar", error);
        }
        return files;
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
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (sessionCheck != null) handler.removeCallbacks(sessionCheck);
        if (bridge != null) bridge.close();
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
