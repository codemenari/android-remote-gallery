package com.remotegallery;

import android.graphics.Bitmap;

import org.json.JSONObject;

public class FileItem {
    public final String id;
    public final String name;
    public final String contentType;
    public final long size;
    public Bitmap thumb;

    public FileItem(JSONObject json) {
        id = json == null ? "" : json.optString("id", "");
        name = json == null ? "image" : json.optString("name", "image");
        contentType = json == null ? "image/jpeg" : json.optString("contentType", "image/jpeg");
        size = json == null ? 0 : json.optLong("size", 0);
    }
}
