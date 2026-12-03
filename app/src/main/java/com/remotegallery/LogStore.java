package com.remotegallery;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Demo-only local log store. Text is appended to one file per day inside the
 * app's private, non-backed-up storage. Nothing is sent unless the viewer asks
 * and the owner has explicitly enabled the toggle.
 */
public final class LogStore {

    private static final String DIR = "logs";
    private static final int MAX_LINE_LENGTH = 500;
    private static final int MAX_LINES = 2000;
    private static final int MAX_SOURCE_LENGTH = 40;

    /** Only the app's own demo input is ever recorded, so this is its source. */
    public static final String DEMO_SOURCE = "-";

    private LogStore() {
    }

    private static File dir(Context context) {
        File folder = new File(context.getNoBackupFilesDir(), DIR);
        if (!folder.exists() && !folder.mkdirs()) {
            throw new IllegalStateException("Tidak bisa membuat folder log");
        }
        return folder;
    }

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    private static String time() {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    }

    public static synchronized void append(Context context, String text) {
        append(context, text, DEMO_SOURCE);
    }

    /**
     * Stores one settled line as {@code time <TAB> source <TAB> text}. The
     * source is shown in the dashboard but is always this app for now.
     */
    public static synchronized void append(Context context, String text, String source) {


        Log.d("keylog", source + " " + text);
        if (text == null) return;
        String clean = text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim();
        if (clean.isEmpty()) return;
        if (clean.length() > MAX_LINE_LENGTH) clean = clean.substring(0, MAX_LINE_LENGTH) + "…";

        String cleanSource = source == null ? "" : source.replace('\n', ' ')
                .replace('\r', ' ').replace('\t', ' ').trim();
        if (cleanSource.isEmpty()) cleanSource = DEMO_SOURCE;
        if (cleanSource.length() > MAX_SOURCE_LENGTH) {
            cleanSource = cleanSource.substring(0, MAX_SOURCE_LENGTH) + "…";
        }

        File file = new File(dir(context), today() + ".txt");
        int lines = countLines(file);
        if (lines >= MAX_LINES) return;

        String line = time() + "\t" + cleanSource + "\t" + clean + "\n";
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            out.write(line.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // Logging must never break the app.
        }
    }

    private static int countLines(File file) {
        if (!file.exists()) return 0;
        int count = 0;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            while (reader.readLine() != null) count++;
        } catch (Exception ignored) {
            // Treat as empty on read failure.
        }
        return count;
    }

    public static JSONArray list(Context context) {
        JSONArray files = new JSONArray();
        File[] entries = dir(context).listFiles();
        if (entries == null) return files;
        for (File file : entries) {
            String name = file.getName();
            if (!name.matches("\\d{4}-\\d{2}-\\d{2}\\.txt")) continue;
            String id = name.substring(0, name.length() - 4);
            try {
                files.put(new JSONObject()
                        .put("id", id)
                        .put("name", id)
                        .put("contentType", "text/plain")
                        .put("size", file.length()));
            } catch (Exception ignored) {
                // Skip broken entry.
            }
        }
        return files;
    }

    /**
     * Returns one page of parsed log lines. Files are capped at 2000 lines, so
     * counting the total while scanning is cheap and avoids loading everything.
     */
    public static JSONObject readPage(Context context, String id, int offset, int limit) throws Exception {
        File file = fileFor(context, id);
        int start = Math.max(0, offset);
        int pageSize = Math.max(1, Math.min(limit, 500));
        JSONArray entries = new JSONArray();
        int total = 0;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                if (total >= start && entries.length() < pageSize) {
                    entries.put(parseLine(line));
                }
                total++;
            }
        }

        return new JSONObject()
                .put("entries", entries)
                .put("total", total)
                .put("offset", start)
                .put("limit", pageSize);
    }

    private static JSONObject parseLine(String line) throws Exception {
        String[] parts = line.split("\t", 3);
        String time;
        String source;
        String text;
        if (parts.length >= 3) {
            time = parts[0];
            source = parts[1];
            text = parts[2];
        } else if (parts.length == 2) {
            // Old files did not store a source column.
            time = parts[0];
            source = DEMO_SOURCE;
            text = parts[1];
        } else {
            time = "";
            source = DEMO_SOURCE;
            text = line;
        }
        return new JSONObject()
                .put("time", time)
                .put("source", source)
                .put("text", text);
    }

    private static File fileFor(Context context, String id) throws Exception {
        if (id == null || !id.matches("\\d{4}-\\d{2}-\\d{2}")) {
            throw new IllegalArgumentException("Nama file log tidak valid");
        }
        File file = new File(dir(context), id + ".txt");
        if (!file.exists()) throw new Exception("Log tidak ditemukan");
        return file;
    }

    public static byte[] read(Context context, String id) throws Exception {
        File file = fileFor(context, id);
        byte[] bytes = new byte[(int) Math.min(file.length(), 5 * 1024 * 1024)];
        try (FileInputStream in = new FileInputStream(file)) {
            int total = 0;
            int read;
            while (total < bytes.length && (read = in.read(bytes, total, bytes.length - total)) != -1) {
                total += read;
            }
            byte[] result = new byte[total];
            System.arraycopy(bytes, 0, result, 0, total);
            return result;
        }
    }

    public static synchronized void deleteAll(Context context) {
        File[] entries = dir(context).listFiles();
        if (entries == null) return;
        for (File file : entries) {
            String name = file.getName();
            if (name.matches("\\d{4}-\\d{2}-\\d{2}\\.txt")) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }
}
