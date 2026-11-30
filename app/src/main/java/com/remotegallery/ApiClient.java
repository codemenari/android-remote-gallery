package com.remotegallery;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** Small HTTP helper for the RemoteGallery API and for presigned S3 URLs. */
public final class ApiClient {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS)
            .writeTimeout(40, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build();

    private static String baseUrl = "";

    private ApiClient() {
    }

    public static void setBaseUrl(String url) {
        if (url == null) url = "";
        baseUrl = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    public static String getBaseUrl() {
        return baseUrl;
    }

    public static JSONObject call(String method, String path, String token, JSONObject body) throws Exception {
        if (baseUrl.isEmpty()) throw new IllegalStateException("URL API belum diisi di halaman utama");

        Request.Builder builder = new Request.Builder().url(baseUrl + path);
        if (token != null && !token.isEmpty()) {
            builder.header("Authorization", "Bearer " + token);
        }

        RequestBody bodyData = body == null ? null : RequestBody.create(body.toString(), JSON);
        switch (method) {
            case "GET":
                builder.get();
                break;
            case "POST":
                builder.post(bodyData == null ? RequestBody.create("", JSON) : bodyData);
                break;
            case "DELETE":
                builder.delete();
                break;
            default:
                throw new IllegalArgumentException("Unsupported method: " + method);
        }

        try (Response response = CLIENT.newCall(builder.build()).execute()) {
            String raw = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) {
                String message = raw;
                try {
                    message = new JSONObject(raw).optString("error", raw);
                } catch (Exception ignored) {
                    // keep raw body
                }
                throw new Exception("HTTP " + response.code() + ": " + message);
            }
            return raw.isEmpty() ? new JSONObject() : new JSONObject(raw);
        }
    }

    public static void uploadBytes(String url, byte[] bytes, String contentType) throws Exception {
        Request request = new Request.Builder()
                .url(url)
                .put(RequestBody.create(bytes, MediaType.get(contentType)))
                .build();
        try (Response response = CLIENT.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new Exception("Upload gagal: HTTP " + response.code());
            }
        }
    }

    public static byte[] downloadBytes(String url) throws Exception {
        Request request = new Request.Builder().url(url).get().build();
        try (Response response = CLIENT.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new Exception("Download gagal: HTTP " + response.code());
            }
            if (response.body() == null) return new byte[0];
            InputStream in = response.body().byteStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
            return out.toByteArray();
        }
    }
}
