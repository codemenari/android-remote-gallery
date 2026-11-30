package com.remotegallery;

import android.app.AlertDialog;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Log;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

public class OwnerActivity extends AppCompatActivity {

    private static final String TAG = "RemoteGallery";

    private EditText codeInput;
    private TextView statusText;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable poller;
    private boolean dialogShowing;
    private String lastRequestedAt = "";

    private final ActivityResultLauncher<PickVisualMediaRequest> pickMedia =
            registerForActivityResult(new ActivityResultContracts.PickMultipleVisualMedia(10), this::uploadUris);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_owner);
        ApiClient.setBaseUrl(SessionStore.get(this, SessionStore.API_BASE));

        codeInput = findViewById(R.id.codeInput);
        statusText = findViewById(R.id.statusText);

        findViewById(R.id.pairBtn).setOnClickListener(v -> pair());
        findViewById(R.id.revokeBtn).setOnClickListener(v -> revoke());

        if (!SessionStore.get(this, SessionStore.OWNER_TOKEN).isEmpty()) {
            statusText.setText("Status: sesi aktif tersimpan");
            startPolling();
            SessionService.start(this);
        }
    }

    @Override
    protected void onDestroy() {
        stopPolling();
        super.onDestroy();
    }

    private void pair() {
        String code = codeInput.getText().toString().trim();
        if (code.length() != 6) {
            Toast.makeText(this, "Kode harus 6 digit", Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(() -> {
            try {
                JSONObject body = new JSONObject()
                        .put("code", code)
                        .put("deviceLabel", android.os.Build.MODEL);
                JSONObject result = ApiClient.call("POST", "/api/pair/approve", null, body);
                SessionStore.set(this, SessionStore.OWNER_TOKEN, result.getString("ownerToken"));
                SessionStore.set(this, SessionStore.SESSION_ID, result.getString("sessionId"));
                SessionStore.set(this, SessionStore.ROLE, "owner");
                runOnUiThread(() -> {
                    statusText.setText("Status: active");
                    Toast.makeText(this, "Sesi aktif", Toast.LENGTH_SHORT).show();
                    startPolling();
                    SessionService.start(this);
                });
            } catch (Exception e) {
                showError(e);
            }
        }).start();
    }

    private void startPolling() {
        stopPolling();
        poller = new Runnable() {
            @Override
            public void run() {
                final Runnable self = this;
                final String token = SessionStore.get(OwnerActivity.this, SessionStore.OWNER_TOKEN);
                if (!token.isEmpty()) {
                    new Thread(() -> {
                        try {
                            JSONObject session = ApiClient.call("GET", "/api/session", token, null);
                            String status = session.optString("status", "");
                            JSONObject request = session.optJSONObject("request");
                            String requestedAt = request == null ? "" : request.optString("requestedAt", "");
                            boolean pending = request != null && request.optBoolean("pending");
                            runOnUiThread(() -> {
                                statusText.setText("Status: " + status);
                                if ("active".equals(status)) SessionService.start(OwnerActivity.this);
                                if (pending && !requestedAt.equals(lastRequestedAt)) {
                                    lastRequestedAt = requestedAt;
                                    showRequestDialog();
                                }
                            });
                        } catch (Exception e) {
                            runOnUiThread(() -> statusText.setText("Error: " + e.getMessage()));
                        }
                        handler.postDelayed(self, 2500);
                    }).start();
                } else {
                    handler.postDelayed(self, 2500);
                }
            }
        };
        handler.post(poller);
    }

    private void stopPolling() {
        if (poller != null) handler.removeCallbacks(poller);
        poller = null;
    }

    private void showRequestDialog() {
        if (dialogShowing) return;
        dialogShowing = true;
        new AlertDialog.Builder(this)
                .setTitle(R.string.request_title)
                .setMessage(R.string.request_message)
                .setPositiveButton(R.string.allow, (dialog, which) -> {
                    respond(true);
                    pickMedia.launch(new PickVisualMediaRequest.Builder()
                            .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly.INSTANCE)
                            .build());
                })
                .setNegativeButton(R.string.deny, (dialog, which) -> respond(false))
                .setOnDismissListener(dialog -> dialogShowing = false)
                .show();
    }

    private void respond(boolean approve) {
        final String token = SessionStore.get(this, SessionStore.OWNER_TOKEN);
        new Thread(() -> {
            try {
                ApiClient.call("POST", "/api/request/respond", token,
                        new JSONObject().put("approve", approve));
            } catch (Exception e) {
                showError(e);
            }
        }).start();
    }

    private void uploadUris(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        final String token = SessionStore.get(this, SessionStore.OWNER_TOKEN);
        new Thread(() -> {
            int uploaded = 0;
            for (Uri uri : uris) {
                try {
                    String[] info = describe(uri);
                    String name = info[0];
                    String mime = info[1];
                    long size = Long.parseLong(info[2]);

                    JSONObject signed = ApiClient.call("POST", "/api/upload-url", token,
                            new JSONObject().put("name", name).put("contentType", mime).put("size", size));

                    byte[] bytes = readBytes(uri);
                    ApiClient.uploadBytes(signed.getString("uploadUrl"), bytes, mime);

                    JSONObject metadata = new JSONObject()
                            .put("fileId", signed.getString("fileId"))
                            .put("objectKey", signed.getString("objectKey"))
                            .put("name", name)
                            .put("contentType", mime)
                            .put("size", bytes.length);
                    ApiClient.call("POST", "/api/files", token, metadata);
                    uploaded++;
                } catch (Exception e) {
                    Log.e(TAG, "Upload gagal", e);
                }
            }
            try {
                ApiClient.call("POST", "/api/upload/done", token, null);
            } catch (Exception e) {
                Log.e(TAG, "Gagal menutup upload", e);
            }
            final int count = uploaded;
            runOnUiThread(() -> Toast.makeText(this, count + " gambar terkirim", Toast.LENGTH_SHORT).show());
        }).start();
    }

    private String[] describe(Uri uri) {
        String name = "image.jpg";
        String mime = "image/jpeg";
        long size = 0;
        Cursor cursor = getContentResolver().query(uri, null, null, null, null);
        if (cursor != null) {
            try {
                if (cursor.moveToFirst()) {
                    int nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (nameIndex >= 0 && cursor.getString(nameIndex) != null) {
                        name = cursor.getString(nameIndex);
                    }
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        size = cursor.getLong(sizeIndex);
                    }
                }
            } finally {
                cursor.close();
            }
        }
        String type = getContentResolver().getType(uri);
        if (type != null && type.startsWith("image/")) mime = type;
        return new String[]{name, mime, String.valueOf(size)};
    }

    private byte[] readBytes(Uri uri) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(uri);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) throw new IOException("Uri tidak bisa dibaca");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
            return out.toByteArray();
        }
    }

    private void revoke() {
        final String token = SessionStore.get(this, SessionStore.OWNER_TOKEN);
        new Thread(() -> {
            try {
                ApiClient.call("DELETE", "/api/session", token, null);
            } catch (Exception e) {
                Log.e(TAG, "Gagal mencabut sesi", e);
            }
            runOnUiThread(() -> {
                stopPolling();
                SessionService.stop(this);
                SessionStore.clearTokens(this);
                statusText.setText("Status: dicabut");
                Toast.makeText(this, "Sesi dicabut", Toast.LENGTH_SHORT).show();
            });
        }).start();
    }

    private void showError(Exception e) {
        runOnUiThread(() -> Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show());
    }
}
