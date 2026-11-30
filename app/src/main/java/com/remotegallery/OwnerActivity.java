package com.remotegallery;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONObject;

public class OwnerActivity extends AppCompatActivity {

    private static final int MEDIA_PERMISSION_REQUEST = 71;

    private EditText apiUrl;
    private EditText codeInput;
    private TextView statusText;

    private final ActivityResultLauncher<String> notificationPermission =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                // The app still works without notifications; the indicator is just less visible.
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_owner);

        apiUrl = findViewById(R.id.apiUrl);
        codeInput = findViewById(R.id.codeInput);
        statusText = findViewById(R.id.statusText);

        String saved = SessionStore.get(this, SessionStore.API_BASE);
        if (saved.isEmpty()) saved = getString(R.string.api_url_default);
        apiUrl.setText(saved);
        ApiClient.setBaseUrl(saved);

        findViewById(R.id.pairBtn).setOnClickListener(v -> pair());
        findViewById(R.id.revokeBtn).setOnClickListener(v -> revoke());

        requestMediaPermissionIfNeeded();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS);
        }

        if (!SessionStore.get(this, SessionStore.OWNER_TOKEN).isEmpty()) {
            statusText.setText("Status: active");
            SessionService.start(this);
        }
    }

    private void requestMediaPermissionIfNeeded() {
        String permission;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permission = Manifest.permission.READ_MEDIA_IMAGES;
        } else {
            permission = Manifest.permission.READ_EXTERNAL_STORAGE;
        }
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{permission}, MEDIA_PERMISSION_REQUEST);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == MEDIA_PERMISSION_REQUEST) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            statusText.setText(granted
                    ? "Status: akses galeri diberikan"
                    : "Status: izin galeri ditolak");
        }
    }

    private boolean persistUrl() {
        String url = apiUrl.getText().toString().trim();
        if (!url.startsWith("https://")) {
            Toast.makeText(this, "URL harus https://", Toast.LENGTH_SHORT).show();
            return false;
        }
        SessionStore.set(this, SessionStore.API_BASE, url);
        ApiClient.setBaseUrl(url);
        return true;
    }

    private void pair() {
        if (!persistUrl()) return;

        String code = codeInput.getText().toString().trim();
        if (code.length() != 6) {
            Toast.makeText(this, "Kode harus 6 digit", Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestMediaPermissionIfNeeded();
            Toast.makeText(this, "Izinkan akses galeri dulu", Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(() -> {
            try {
                JSONObject body = new JSONObject()
                        .put("code", code)
                        .put("deviceLabel", android.os.Build.MODEL);
                JSONObject result = ApiClient.call("POST", "/api/pair/approve", null, body);
                SessionStore.set(this, SessionStore.OWNER_TOKEN, result.getString("ownerToken"));
                runOnUiThread(() -> {
                    statusText.setText("Status: active");
                    Toast.makeText(this, "Sesi aktif. Viewer bisa melihat galeri Anda.", Toast.LENGTH_SHORT).show();
                    SessionService.start(this);
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    private void revoke() {
        final String token = SessionStore.get(this, SessionStore.OWNER_TOKEN);
        new Thread(() -> {
            try {
                if (!token.isEmpty()) ApiClient.call("DELETE", "/api/session", token, null);
            } catch (Exception ignored) {
                // Revoke locally even when the server is unreachable.
            }
            runOnUiThread(() -> {
                SessionService.stop(this);
                SessionStore.clearTokens(this);
                statusText.setText("Status: dicabut");
                Toast.makeText(this, "Sesi dicabut", Toast.LENGTH_SHORT).show();
            });
        }).start();
    }
}
