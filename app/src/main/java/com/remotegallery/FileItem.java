package com.remotegallery;

import org.json.JSONObject;

public class FileItem {
    public final String id;
    public final String name;
    public final String contentType;
    public final long size;
    public final String url;

    public FileItem(JSONObject json) {
        id = json.optString("id", "");
        name = json.optString("name", "image");
        contentType = json.optString("contentType", "image/jpeg");
        size = json.optLong("size", 0);
        url = json.optString("url", "");
    }
}
