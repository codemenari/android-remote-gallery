package com.remotegallery;

import android.Manifest;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

public class MainActivity extends AppCompatActivity {

    private EditText apiUrl;

    private final ActivityResultLauncher<String> notificationPermission =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                // The app still works without notifications; the active-session indicator is just less visible.
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        apiUrl = findViewById(R.id.apiUrl);
        String saved = SessionStore.get(this, SessionStore.API_BASE);
        apiUrl.setText(saved.isEmpty() ? getString(R.string.api_url_default) : saved);

        findViewById(R.id.saveUrl).setOnClickListener(v -> {
            String url = apiUrl.getText().toString().trim();
            if (!url.startsWith("https://")) {
                Toast.makeText(this, "URL harus https://", Toast.LENGTH_SHORT).show();
                return;
            }
            SessionStore.set(this, SessionStore.API_BASE, url);
            ApiClient.setBaseUrl(url);
            Toast.makeText(this, "URL tersimpan", Toast.LENGTH_SHORT).show();
        });

        findViewById(R.id.ownerBtn).setOnClickListener(v -> {
            persistUrl();
            startActivity(new Intent(this, OwnerActivity.class));
        });

        findViewById(R.id.viewerBtn).setOnClickListener(v -> {
            persistUrl();
            startActivity(new Intent(this, ViewerActivity.class));
        });

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS);
        } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            notificationPermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
    }

    private void persistUrl() {
        String url = apiUrl.getText().toString().trim();
        if (url.startsWith("https://")) {
            SessionStore.set(this, SessionStore.API_BASE, url);
            ApiClient.setBaseUrl(url);
        }
    }
}
