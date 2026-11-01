package com.gathin.tvhome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The theme file's memory: before every successful write the previous config.json is snapshotted
 * into files/backups/, and a line lands in backups/history.jsonl recording what changed — which
 * key, from which value to which. Any earlier state can be restored from there.
 *
 * The PC tool edits the file over adb, out of this process's sight; {@link #reconcile} runs when
 * the launcher starts, notices the live file no longer matches the last state tracked here, and
 * snapshots the replaced state the same way. Old snapshots are cleaned on the same occasion: the
 * TV is offline most of the time, so there is no background timer — the checks ride along with
 * starts and writes. Keeping rules: at most {@link #KEEP_COUNT} snapshots and none older than
 * {@link #KEEP_DAYS} days, whichever hits first; a snapshot is a few KB, so 100 of them cost
 * less than a single wallpaper.
 *
 * Pure Java (no android.*): the tests run on the JVM, like SettingsOverlayTest.
 */
final class ConfigHistory {
    static final int KEEP_COUNT = 100;
    static final long KEEP_DAYS = 180;

    private final File dir;            // files/backups
    private final File liveConfig;     // files/config.json

    /** @param filesDir the launcher's external files dir (the one Config.dir(ctx) returns). */
    ConfigHistory(File filesDir, File liveConfig) {
        this.dir = new File(filesDir, "backups");
        this.liveConfig = liveConfig;
    }

    File dir() {
        return dir;
    }

    File historyFile() {
        return new File(dir, "history.jsonl");
    }

    // ---------- the hook the overlay calls ----------

    /**
     * Snapshots `oldJson` (the state before the write) and records the diff towards `newJson`.
     * Anything failing here must never block the write itself, so problems only log.
     */
    void beforeWrite(JSONObject oldJson, JSONObject newJson, String source, String action) {
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            String backupName = null;
            if (oldJson != null && oldJson.length() > 0) {
                backupName = backupName();
                write(new File(dir, backupName), oldJson.toString(2));
            }
            JSONArray changes = diff(oldJson, newJson);
            appendHistory(source, action, changes, backupName);
            writeLastState(newJson);
            cleanup();
        } catch (Exception ignored) {
            // History is a convenience; the theme file itself matters more.
        }
    }

    /**
     * Start-of-day check: the live file vs the last state tracked here. A difference means
     * somebody edited config.json behind our back (the PC tool over adb, a pushed theme) —
     * snapshot the replaced state. Also runs the cleanup, since we are already up.
     *
     * @return the number of external changes recorded (0 or 1).
     */
    int reconcile(String source) {
        try {
            JSONObject live = readFileAsJson(liveConfig);
            JSONObject last = readFileAsJson(lastStateFile());
            cleanup();
            if (live == null) return 0;
            if (last == null) {
                // First run: nothing was tracked before, so there is nothing to snapshot —
                // the live state becomes the baseline.
                if (dir.isDirectory() || dir.mkdirs()) writeLastState(live);
                return 0;
            }
            if (last.toString().equals(live.toString())) return 0;
            if (!dir.isDirectory() && !dir.mkdirs()) return 0;
            String backupName = backupName();
            write(new File(dir, backupName), last.toString(2));
            appendHistory(source, "external", diff(last, live), backupName);
            writeLastState(live);
            return 1;
        } catch (Exception ignored) {
            return 0;
        }
    }

    /**
     * One human-readable summary of a change list — the same wording every surface shows. The
     * weather place's three keys fold into one line; booleans read as `onWord`/`offWord`; an
     * empty value reads as `unsetWord`. `labels` maps technical keys to display names; unknown
     * keys pass through. At most `maxLines` lines, then an ellipsis.
     */
    static String describe(JSONArray changes, java.util.Map<String, String> labels,
                           String onWord, String offWord, String unsetWord, int maxLines) {
        if (changes == null) return "";
        java.util.List<String> keys = new ArrayList<>();
        for (int i = 0; i < changes.length(); i++) {
            JSONObject c = changes.optJSONObject(i);
            if (c != null) keys.add(c.optString("key"));
        }
        boolean weatherTriple = keys.contains("weather_latitude") && keys.contains("weather_longitude")
                && keys.contains("weather_place");
        StringBuilder b = new StringBuilder();
        int lines = 0;
        for (int i = 0; i < changes.length(); i++) {
            JSONObject c = changes.optJSONObject(i);
            if (c == null) continue;
            if (weatherTriple && "weather_latitude".equals(c.optString("key"))) continue;   // folded below
            if (weatherTriple && "weather_longitude".equals(c.optString("key"))) continue;
            String key = c.optString("key");
            String label = labels != null && labels.containsKey(key) ? labels.get(key) : key;
            String to = c.optString("to");
            if (++lines > maxLines) {
                b.append("\n…");
                break;
            }
            if (b.length() > 0) b.append("\n");
            b.append(label).append("：").append(word(c.optString("from"), onWord, offWord, unsetWord))
             .append(" → ").append(word(to, onWord, offWord, unsetWord));
        }
        return b.toString();
    }

    private static String word(String v, String onWord, String offWord, String unsetWord) {
        if (v == null || v.isEmpty()) return unsetWord;
        if (v.equals("true")) return onWord;
        if (v.equals("false")) return offWord;
        return v;
    }

    // ---------- restore (served by the settings screen and the phone page) ----------

    /** Snapshot file names, newest first, as they can be restored. */
    List<String> backups() {
        File[] files = dir.listFiles((d, n) -> n.startsWith("config-") && n.endsWith(".json"));
        if (files == null) return new ArrayList<>();
        Arrays.sort(files, (a, b) -> b.getName().compareTo(a.getName()));
        List<String> out = new ArrayList<>();
        for (File f : files) out.add(f.getName());
        return out;
    }

    /** The recorded history, newest first; broken lines are skipped. */
    List<JSONObject> history() {
        List<JSONObject> out = new ArrayList<>();
        String text = read(historyFile());
        if (text == null) return out;
        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.isEmpty()) continue;
            try {
                out.add(new JSONObject(line));
            } catch (Exception badLine) {
                // A half-written last line (power cut mid-append) is not fatal.
            }
        }
        java.util.Collections.reverse(out);
        return out;
    }

    /** Restores a snapshot: the current file is snapshotted first, then the backup takes over. */
    boolean restore(String backupName, String source) {
        if (backupName == null || !backupName.matches("config-[0-9-]+\\.json")) return false;
        File backup = new File(dir, backupName);
        JSONObject from = readFileAsJson(backup);
        if (from == null) return false;
        JSONObject current = readFileAsJson(liveConfig);
        // The state being replaced is worth as much as the one being restored: snapshot it, and
        // the history entry points at it, so a restore is itself undoable.
        String preRestore = null;
        if (current != null && current.length() > 0) {
            preRestore = backupName();
            String currentText;
            try {
                currentText = current.toString(2);
            } catch (Exception e) {
                return false;
            }
            if (!write(new File(dir, preRestore), currentText)) return false;
        }
        String text;
        try {
            text = from.toString(2);
        } catch (Exception e) {
            return false;
        }
        if (!write(liveConfig, text)) return false;
        writeLastState(from);
        try {
            JSONObject line = new JSONObject();
            line.put("at", System.currentTimeMillis());
            line.put("source", source == null ? "unknown" : source);
            line.put("action", "restore");
            line.put("changes", diff(current, from));
            line.put("backup", preRestore == null ? "" : preRestore);
            line.put("from", backupName);
            File f = historyFile();
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
        } catch (Exception ignored) {
        }
        cleanup();
        return true;
    }

    // ---------- housekeeping ----------

    /** Drops snapshots older than KEEP_DAYS, then keeps only the newest KEEP_COUNT. */
    int cleanup() {
        int removed = 0;
        File[] files = dir.listFiles((d, n) -> n.startsWith("config-") && n.endsWith(".json"));
        if (files == null) return 0;
        Arrays.sort(files, (a, b) -> b.getName().compareTo(a.getName()));
        long oldest = System.currentTimeMillis() - KEEP_DAYS * 24L * 60 * 60 * 1000;
        for (int i = 0; i < files.length; i++) {
            boolean tooOld = files[i].lastModified() < oldest;
            boolean overCount = i >= KEEP_COUNT;
            if ((tooOld || overCount) && files[i].delete()) removed++;
        }
        pruneHistory();
        return removed;
    }

    /** Keeps history.jsonl as long as the snapshots it refers to; broken lines get dropped. */
    private void pruneHistory() {
        List<JSONObject> items = history();   // newest first already
        if (items.isEmpty()) return;
        StringBuilder b = new StringBuilder();
        int kept = 0;
        for (int i = items.size() - 1; i >= 0; i--) {   // oldest first for the file
            if (kept++ >= KEEP_COUNT) break;
            try {
                b.append(items.get(i).toString()).append('\n');
            } catch (Exception skipped) {
                kept--;
            }
        }
        write(historyFile(), b.toString());
    }

    // ---------- pieces ----------

    private File lastStateFile() {
        return new File(dir, "last.json");
    }

    private void writeLastState(JSONObject json) {
        try {
            write(lastStateFile(), json.toString(2));
        } catch (Exception ignored) {
        }
    }

    /** Keywise difference; values go into the log as short strings, arrays kept whole if small. */
    static JSONArray diff(JSONObject from, JSONObject to) {
        JSONArray out = new JSONArray();
        if (from == null) from = new JSONObject();
        if (to == null) to = new JSONObject();
        JSONArray names = new JSONArray();
        for (String k : keySet(from)) names.put(k);
        for (String k : keySet(to)) if (!from.has(k)) names.put(k);
        for (int i = 0; i < names.length(); i++) {
            String key = names.optString(i);
            Object a = from.opt(key), b = to.opt(key);
            if (String.valueOf(a).equals(String.valueOf(b))) continue;
            try {
                JSONObject c = new JSONObject();
                c.put("key", key);
                c.put("from", compact(a));
                c.put("to", compact(b));
                out.put(c);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static List<String> keySet(JSONObject o) {
        List<String> out = new ArrayList<>();
        java.util.Iterator<String> it = o.keys();
        while (it.hasNext()) out.add(it.next());
        java.util.Collections.sort(out);
        return out;
    }

    /** One line, readable in a list: "62" or "true" or ["a","b"] cut off when enormous. */
    private static String compact(Object v) {
        String s = v == null ? "" : String.valueOf(v);
        return s.length() > 120 ? s.substring(0, 117) + "..." : s;
    }

    private String backupName() {
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        String name = "config-" + stamp + ".json";
        for (int n = 2; new File(dir, name).isFile(); n++)
            name = "config-" + stamp + "-" + n + ".json";
        return name;
    }

    private void appendHistory(String source, String action, JSONArray changes, String backupName) {
        try {
            JSONObject line = new JSONObject();
            line.put("at", System.currentTimeMillis());
            line.put("source", source == null ? "unknown" : source);
            line.put("action", action == null ? "write" : action);
            line.put("changes", changes == null ? new JSONArray() : changes);
            line.put("backup", backupName == null ? "" : backupName);
            File f = historyFile();
            File parent = f.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return;
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
        } catch (Exception ignored) {
        }
    }

    private static JSONObject readFileAsJson(File f) {
        String text = read(f);
        if (text == null || text.trim().isEmpty()) return null;
        if (text.startsWith("﻿")) text = text.substring(1);
        try {
            JSONObject o = new JSONObject(text.trim());
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    private static String read(File f) {
        if (f == null || !f.isFile()) return null;
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 512 * 1024)];
            int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            return new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean write(File f, String text) {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        } catch (Exception e) {
            return false;
        }
        try {
            java.nio.file.Files.move(tmp.toPath(), f.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (Exception e) {
            tmp.delete();
            return false;
        }
    }
}
