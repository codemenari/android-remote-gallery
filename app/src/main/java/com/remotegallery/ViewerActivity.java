package com.remotegallery;

import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

public class ViewerActivity extends AppCompatActivity {

    private static final String TAG = "RemoteGallery";

    private TextView statusText;
    private FileAdapter adapter;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable poller;
    private String lastRequestedAt = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_viewer);
        ApiClient.setBaseUrl(SessionStore.get(this, SessionStore.API_BASE));

        statusText = findViewById(R.id.statusText);
        RecyclerView recyclerView = findViewById(R.id.recyclerView);
        recyclerView.setLayoutManager(new LinearLayoutManager(this));
        adapter = new FileAdapter(this::showFileDialog);
        recyclerView.setAdapter(adapter);

        findViewById(R.id.requestAccessBtn).setOnClickListener(v -> requestAccess());
        findViewById(R.id.requestFilesBtn).setOnClickListener(v -> requestFiles());
        findViewById(R.id.refreshBtn).setOnClickListener(v -> loadFiles());
        findViewById(R.id.revokeBtn).setOnClickListener(v -> revoke());

        if (!SessionStore.get(this, SessionStore.VIEWER_TOKEN).isEmpty()) {
            startPolling();
        }
    }

    @Override
    protected void onDestroy() {
        stopPolling();
        super.onDestroy();
    }

    private void requestAccess() {
        new Thread(() -> {
            try {
                JSONObject result = ApiClient.call("POST", "/api/pair", null, null);
                SessionStore.set(this, SessionStore.VIEWER_TOKEN, result.getString("viewerToken"));
                SessionStore.set(this, SessionStore.SESSION_ID, result.getString("sessionId"));
                SessionStore.set(this, SessionStore.ROLE, "viewer");
                String code = result.getString("code");
                runOnUiThread(() -> {
                    new AlertDialog.Builder(this)
                            .setTitle("Kode pairing")
                            .setMessage("Berikan kode ini ke pemilik perangkat:\n\n" + code
                                    + "\n\nSesi akan aktif setelah pemilik menekan Izinkan.")
                            .setPositiveButton(R.string.ok, null)
                            .show();
                    startPolling();
                });
            } catch (Exception e) {
                showError(e);
            }
        }).start();
    }

    private void requestFiles() {
        final String token = SessionStore.get(this, SessionStore.VIEWER_TOKEN);
        if (token.isEmpty()) {
            Toast.makeText(this, "Minta akses dulu", Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(() -> {
            try {
                ApiClient.call("POST", "/api/request", token, null);
                runOnUiThread(() -> {
                    Toast.makeText(this, "Permintaan dikirim", Toast.LENGTH_SHORT).show();
                    startPolling();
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
                final String token = SessionStore.get(ViewerActivity.this, SessionStore.VIEWER_TOKEN);
                if (!token.isEmpty()) {
                    new Thread(() -> {
                        try {
                            JSONObject session = ApiClient.call("GET", "/api/session", token, null);
                            String status = session.optString("status", "");
                            JSONObject request = session.optJSONObject("request");
                            String requestedAt = request == null ? "" : request.optString("requestedAt", "");
                            boolean approved = request != null && request.optBoolean("approved");
                            runOnUiThread(() -> {
                                statusText.setText("Status: " + ("active".equals(status)
                                        ? "terhubung" : "menunggu persetujuan"));
                                if ("active".equals(status) && approved && !requestedAt.equals(lastRequestedAt)) {
                                    lastRequestedAt = requestedAt;
                                    loadFiles();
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

    private void loadFiles() {
        final String token = SessionStore.get(this, SessionStore.VIEWER_TOKEN);
        new Thread(() -> {
            try {
                JSONObject result = ApiClient.call("GET", "/api/files", token, null);
                JSONArray array = result.optJSONArray("files");
                List<FileItem> items = new ArrayList<>();
                if (array != null) {
                    for (int i = 0; i < array.length(); i++) {
                        items.add(new FileItem(array.getJSONObject(i)));
                    }
                }
                runOnUiThread(() -> adapter.submit(items));
            } catch (Exception e) {
                showError(e);
            }
        }).start();
    }

    private void showFileDialog(FileItem item) {
        final String token = SessionStore.get(this, SessionStore.VIEWER_TOKEN);
        new Thread(() -> {
            try {
                JSONObject result = ApiClient.call("GET", "/api/files/" + item.id + "/url", token, null);
                final String url = result.getString("url");
                final String name = result.optString("name", item.name);
                final String mime = result.optString("contentType", item.contentType);
                runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle(name)
                        .setItems(new CharSequence[]{
                                getString(R.string.open), getString(R.string.download)
                        }, (dialog, which) -> {
                            if (which == 0) openUrl(url, mime);
                            else download(url, name, mime);
                        })
                        .setNegativeButton(R.string.cancel, null)
                        .show());
            } catch (Exception e) {
                showError(e);
            }
        }).start();
    }

    private void openUrl(String url, String mime) {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        intent.setDataAndType(Uri.parse(url), mime);
        startActivity(Intent.createChooser(intent, getString(R.string.open)));
    }

    private void download(String url, String name, String mime) {
        new Thread(() -> {
            try {
                byte[] bytes = ApiClient.downloadBytes(url);
                saveToDownloads(name, mime, bytes);
                runOnUiThread(() -> Toast.makeText(this, "Tersimpan di Downloads: " + name,
                        Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
                showError(e);
            }
        }).start();
    }

    private void saveToDownloads(String name, String mime, byte[] bytes) throws Exception {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
            values.put(MediaStore.Downloads.MIME_TYPE, mime);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new Exception("Gagal membuat file download");
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new Exception("Gagal membuka file download");
                out.write(bytes);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            getContentResolver().update(uri, done, null, null);
        } else {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists() && !dir.mkdirs()) throw new Exception("Folder Downloads tidak tersedia");
            File file = new File(dir, name);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(bytes);
            }
        }
    }

    private void revoke() {
        final String token = SessionStore.get(this, SessionStore.VIEWER_TOKEN);
        new Thread(() -> {
            try {
                ApiClient.call("DELETE", "/api/session", token, null);
            } catch (Exception e) {
                Log.e(TAG, "Gagal mencabut sesi", e);
            }
            runOnUiThread(() -> {
                stopPolling();
                SessionStore.clearTokens(this);
                adapter.submit(new ArrayList<>());
                statusText.setText("Status: dicabut");
            });
        }).start();
    }

    private void showError(Exception e) {
        runOnUiThread(() -> Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show());
    }
}
