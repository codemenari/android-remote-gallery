package com.remotegallery;

import android.app.AlertDialog;
import android.content.ContentValues;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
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

    private TextView statusText;
    private FileAdapter adapter;
    private RemoteBridge bridge;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_viewer);
        ApiClient.setBaseUrl(SessionStore.get(this, SessionStore.API_BASE));

        statusText = findViewById(R.id.statusText);
        RecyclerView recyclerView = findViewById(R.id.recyclerView);
        recyclerView.setLayoutManager(new LinearLayoutManager(this));
        adapter = new FileAdapter(this::download);
        recyclerView.setAdapter(adapter);

        findViewById(R.id.requestAccessBtn).setOnClickListener(v -> requestAccess());
        findViewById(R.id.refreshBtn).setOnClickListener(v -> requestList());
        findViewById(R.id.revokeBtn).setOnClickListener(v -> revoke());

        if (!SessionStore.get(this, SessionStore.VIEWER_TOKEN).isEmpty()) connect();
    }

    @Override
    protected void onDestroy() {
        if (bridge != null) bridge.close();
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
                                    + "\n\nSetelah disetujui, daftar gambar langsung dimuat.")
                            .setPositiveButton(R.string.ok, null)
                            .show();
                    connect();
                });
            } catch (Exception e) {
                showError(e);
            }
        }).start();
    }

    private void connect() {
        if (bridge != null) bridge.close();
        String token = SessionStore.get(this, SessionStore.VIEWER_TOKEN);
        if (token.isEmpty()) return;

        bridge = RemoteBridge.open(ApiClient.getBaseUrl(), "viewer", token,
                new RemoteBridge.Listener() {
                    @Override
                    public void onState(String state) {
                        runOnUiThread(() -> {
                            if ("online".equals(state)) {
                                statusText.setText("Status: terhubung");
                                requestList();
                            } else {
                                statusText.setText("Status: menunggu pemilik online");
                            }
                        });
                    }

                    @Override
                    public void onMessage(JSONObject message) {
                        if ("error".equals(message.optString("type"))) {
                            showError(new Exception(message.optString("error", "Error relay")));
                        }
                    }
                });
    }

    private void requestList() {
        RemoteBridge current = bridge;
        if (current == null || !current.isOnline()) {
            statusText.setText("Status: HP pemilik belum online");
            return;
        }
        current.request("list", null, message -> {
            JSONArray array = message.optJSONArray("files");
            List<FileItem> items = new ArrayList<>();
            if (array != null) {
                for (int i = 0; i < array.length(); i++) {
                    items.add(new FileItem(array.optJSONObject(i)));
                }
            }
            runOnUiThread(() -> {
                adapter.submit(items);
                statusText.setText(items.isEmpty()
                        ? "Status: tidak ada gambar di perangkat pemilik"
                        : "Status: " + items.size() + " gambar ditemukan");
            });
            for (FileItem item : items) loadThumb(item);
        });
    }

    private void loadThumb(FileItem item) {
        RemoteBridge current = bridge;
        if (current == null) return;
        current.request("thumb", item.id, message -> {
            String data = message.optString("data");
            if (data.isEmpty()) return;
            byte[] bytes = Base64.decode(data, Base64.NO_WRAP);
            Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bitmap == null) return;
            runOnUiThread(() -> {
                item.thumb = bitmap;
                adapter.notifyDataSetChanged();
            });
        });
    }

    private void download(FileItem item) {
        RemoteBridge current = bridge;
        if (current == null) return;
        runOnUiThread(() -> statusText.setText("Status: mengirim " + item.name + "…"));
        current.request("file", item.id, message -> {
            String data = message.optString("data");
            if (data.isEmpty()) {
                showError(new Exception(message.optString("error", "Gagal mengambil gambar")));
                return;
            }
            byte[] bytes = Base64.decode(data, Base64.NO_WRAP);
            String name = message.optString("name", item.name);
            String mime = message.optString("contentType", item.contentType);
            try {
                saveToDownloads(name, mime, bytes);
                runOnUiThread(() -> Toast.makeText(this,
                        "Tersimpan di Downloads: " + name, Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
                showError(e);
            }
        });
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
            try (FileOutputStream out = new FileOutputStream(new File(dir, name))) {
                out.write(bytes);
            }
        }
    }

    private void revoke() {
        final String token = SessionStore.get(this, SessionStore.VIEWER_TOKEN);
        new Thread(() -> {
            try {
                if (!token.isEmpty()) ApiClient.call("DELETE", "/api/session", token, null);
            } catch (Exception ignored) {
                // Clear local state anyway.
            }
            runOnUiThread(() -> {
                if (bridge != null) bridge.close();
                bridge = null;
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
