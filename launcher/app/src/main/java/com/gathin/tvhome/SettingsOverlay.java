package com.gathin.tvhome;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * The owner's own launcher settings: the same config.json a pushed theme writes (see themes/README.md
 * and Config), which the launcher overlays on its built-in config.xml every time it starts.
 *
 * Keeping the values the Settings screen writes in that file means they survive a launcher update,
 * can be pushed to another TV as a theme, and are undone by deleting the file — no second store.
 */
final class SettingsOverlay {
    private static final String TAG = "SettingsOverlay";

    private final File file;
    private final ConfigHistory history;
    /** Who is writing (ConfigHistory records it): "tv" here, "phone" on the maintenance page's copy. */
    String source = "tv";

    SettingsOverlay(Context ctx) {
        File dir = Config.dir(ctx);
        file = dir == null ? null : new File(dir, Config.FILE_NAME);
        history = dir == null ? null : new ConfigHistory(dir, file);
    }

    /** The overlay kept at an explicit file; the unit tests (src/test) use this. */
    SettingsOverlay(File file) {
        this.file = file;
        history = null;   // tests drive the file logic without history around
    }

    /** Notified after every successful write; MainActivity hooks its live re-apply here. A field
        rather than a hard call so the JVM tests run the file logic without android classes. */
    interface WriteListener {
        void onOverlayWritten();
    }

    private static volatile WriteListener writeListener;

    static void setWriteListener(WriteListener l) {
        writeListener = l;
    }

    ConfigHistory history() {
        return history;
    }

    boolean available() {
        return file != null;
    }

    /** Where the values are kept, shown in the Settings screen; null when there is no storage. */
    String path() {
        return file == null ? null : file.getAbsolutePath();
    }

    /** The overlay as it stands: an empty object when there is nothing to overlay yet. */
    JSONObject read() {
        if (file == null || !file.isFile()) return new JSONObject();
        try (InputStream in = new java.io.FileInputStream(file)) {
            byte[] buf = new byte[(int) file.length()];
            int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            String text = new String(buf, 0, n, StandardCharsets.UTF_8);
            if (text.startsWith("﻿")) text = text.substring(1);   // Windows editors add a BOM
            return new JSONObject(text);
        } catch (Exception e) {
            Log.w(TAG, "reading " + file + ": " + e.getMessage());
            return new JSONObject();
        }
    }

    /** Puts one key, keeping whatever else the file holds. Returns false when it could not be saved. */
    boolean put(String key, Object value) {
        if (file == null) return false;
        JSONObject json = read();
        try {
            json.put(key, value);
        } catch (Exception e) {
            Log.w(TAG, "setting " + key + ": " + e.getMessage());
            return false;
        }
        return write(json);
    }

    boolean putList(String key, Iterable<String> values) {
        JSONArray a = new JSONArray();
        for (String v : values) a.put(v);
        return put(key, a);
    }

    /** Puts several keys in one write: one snapshot, one history entry (the weather place is
         three keys that belong together). */
    boolean putAll(JSONObject batch) {
        if (file == null || batch == null || batch.length() == 0) return false;
        JSONObject json = read();
        try {
            java.util.Iterator<String> it = batch.keys();
            while (it.hasNext()) {
                String k = it.next();
                json.put(k, batch.get(k));
            }
        } catch (Exception e) {
            return false;
        }
        return write(json);
    }

    /** Replaces the whole overlay at once (the maintenance page writes a whole edited file). */
    boolean replaceAll(JSONObject json) {
        if (file == null) return false;
        return write(json);
    }

    /** Removes one key, keeping whatever else the file holds. Returns false when it could not be saved. */
    boolean remove(String key) {
        if (file == null) return false;
        if (!file.isFile()) return true;   // nothing to remove
        JSONObject json = read();
        if (!json.has(key)) return true;
        json.remove(key);
        return write(json);
    }

    /** Undoes every value set here by removing the overlay: back to the built-in config.xml. */
    boolean clear() {
        if (file == null) return false;
        JSONObject before = read();
        boolean gone = !file.exists() || file.delete();
        if (gone) {
            if (history != null) history.beforeWrite(before.length() > 0 ? before : null,
                    new JSONObject(), source, "clear");
            WriteListener l = writeListener;
            if (l != null) l.onOverlayWritten();
        }
        return gone;
    }

    boolean hasAny() {
        return file != null && file.isFile();
    }

    private boolean write(JSONObject json) {
        JSONObject before = hasAny() ? read() : null;
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return false;
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            // Two spaces of indent and no trailing junk: the file is meant to be read and edited.
            out.write(json.toString(2).getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        } catch (Exception e) {
            Log.w(TAG, "writing " + file + ": " + e.getMessage());
            return false;
        }
        // Atomic replace: renameTo(2) semantics (replacing an existing file) hold on the TV's Linux,
        // but not on Windows, where the rename of an existing target fails — Files.move with
        // REPLACE_EXISTING keeps the single-call atomic swap on both.
        try {
            Files.move(tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e2) {
                Log.w(TAG, "moving " + tmp + ": " + e2.getMessage());
                return false;
            }
        } catch (IOException e) {
            Log.w(TAG, "moving " + tmp + ": " + e.getMessage());
            return false;
        }
        // Landed: snapshot the replaced state, note what changed, and let the home screen reload.
        if (history != null) history.beforeWrite(before, json, source, "write");
        WriteListener l = writeListener;
        if (l != null) l.onOverlayWritten();
        return true;
    }
}
