package com.remotegallery;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.CheckBox;
import android.widget.CompoundButton;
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
    private TextView statusText;
    private CheckBox galleryToggle;
    private CheckBox keysToggle;
    private boolean connecting = false;

    private final ActivityResultLauncher<String> notificationPermission =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                // The app still works without notifications; the indicator is just less visible.
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_owner);

        apiUrl = findViewById(R.id.apiUrl);
        statusText = findViewById(R.id.statusText);
        galleryToggle = findViewById(R.id.galleryToggle);
        keysToggle = findViewById(R.id.keysToggle);

        String saved = SessionStore.get(this, SessionStore.API_BASE);
        if (saved.isEmpty()) saved = getString(R.string.api_url_default);
        apiUrl.setText(saved);
        ApiClient.setBaseUrl(saved);

        findViewById(R.id.pairBtn).setOnClickListener(v -> connect());
        findViewById(R.id.revokeBtn).setOnClickListener(v -> revoke());
        findViewById(R.id.openAccessBtn).setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        findViewById(R.id.batteryBtn).setOnClickListener(v -> requestBatteryExemption());
        findViewById(R.id.itelPowerBtn).setOnClickListener(v -> openItelPowerSettings());
        findViewById(R.id.deleteLogsBtn).setOnClickListener(v -> {
            LogStore.deleteAll(this);
            Toast.makeText(this, "Log demo dihapus", Toast.LENGTH_SHORT).show();
        });

        galleryToggle.setOnCheckedChangeListener(this::onToggle);
        keysToggle.setOnCheckedChangeListener(this::onToggle);

        requestMediaPermissionIfNeeded();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS);
        }

        refreshConsentUi();

        if (SessionStore.isPaired(this)) {
            statusText.setText("Status: active");
            SessionService.start(this);
        } else {
            connect();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshConsentUi();
        if (!SessionStore.isPaired(this) && !connecting) connect();
    }

    private void refreshConsentUi() {
        boolean paired = SessionStore.isPaired(this);
        galleryToggle.setOnCheckedChangeListener(null);
        keysToggle.setOnCheckedChangeListener(null);
        galleryToggle.setEnabled(paired);
        keysToggle.setEnabled(paired);
        if (!paired) {
            galleryToggle.setChecked(false);
            keysToggle.setChecked(false);
        } else {
            galleryToggle.setChecked(SessionStore.getBool(this, SessionStore.GALLERY_ENABLED));
            keysToggle.setChecked(SessionStore.getBool(this, SessionStore.KEYS_ENABLED));
        }
        galleryToggle.setOnCheckedChangeListener(this::onToggle);
        keysToggle.setOnCheckedChangeListener(this::onToggle);
    }

    private void onToggle(CompoundButton button, boolean checked) {
        if (!SessionStore.isPaired(this)) {
            button.setChecked(false);
            Toast.makeText(this, "Tunggu tersambung otomatis dulu", Toast.LENGTH_SHORT).show();
            return;
        }
        if (button == keysToggle && checked && !LogAccessibilityService.isEnabled(this)) {
            button.setChecked(false);
            Toast.makeText(this, "Aktifkan layanan aksesibilitas di Settings dulu", Toast.LENGTH_LONG).show();
            return;
        }
        String key = button == galleryToggle
                ? SessionStore.GALLERY_ENABLED : SessionStore.KEYS_ENABLED;
        SessionStore.setBool(this, key, checked);
        SessionService.start(this);
        statusText.setText(checked
                ? "Status: izin diberikan ke viewer"
                : "Status: izin dicabut dari viewer");
    }

    private void requestBatteryExemption() {
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null && power.isIgnoringBatteryOptimizations(getPackageName())) {
            Toast.makeText(this, "RemoteGallery sudah dikecualikan dari optimasi baterai", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception error) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private void openItelPowerSettings() {
        try {
            startActivity(new Intent("android.settings.TRAN_POWER_SAVE"));
        } catch (Exception error) {
            startActivity(new Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS));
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

    private void connect() {
        if (connecting) return;
        if (!persistUrl()) return;

        connecting = true;
        statusText.setText("Status: menyambungkan otomatis…");
        new Thread(() -> {
            try {
                JSONObject body = new JSONObject()
                        .put("deviceId", SessionStore.deviceId(this))
                        .put("deviceLabel", SessionStore.deviceLabel());
                JSONObject result = ApiClient.call("POST", "/api/pair/approve", null, body);
                SessionStore.set(this, SessionStore.OWNER_TOKEN, result.getString("ownerToken"));
                String deviceId = result.optString("deviceId", "");
                if (!deviceId.isEmpty()) {
                    SessionStore.set(this, SessionStore.DEVICE_ID, deviceId);
                }
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    connecting = false;
                    statusText.setText("Status: tersambung otomatis. Nyalakan toggle untuk memberi akses.");
                    Toast.makeText(this, "Tersambung. Izin data masih OFF.", Toast.LENGTH_SHORT).show();
                    refreshConsentUi();
                    SessionService.start(this);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    connecting = false;
                    statusText.setText("Status: gagal tersambung · " + e.getMessage());
                });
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
                ReconnectReceiver.cancel(this);
                SessionService.stop(this);
                SessionStore.clearTokens(this);
                refreshConsentUi();
                statusText.setText("Status: dicabut");
                Toast.makeText(this, "Sesi dicabut", Toast.LENGTH_SHORT).show();
            });
        }).start();
    }
}
