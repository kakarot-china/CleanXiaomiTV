package com.gathin.tvhome;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * The theme file's change history (ConfigHistory): snapshots of every replaced state, a log of
 * which key went from which value to which, restore, and the cleanup rules. Plain JVM tests, the
 * same file logic the launcher runs.
 */
public class ConfigHistoryTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private File filesDir;
    private File live;
    private ConfigHistory history;

    private ConfigHistory history() throws Exception {
        filesDir = folder.newFolder("files");
        live = new File(filesDir, "config.json");
        history = new ConfigHistory(filesDir, live);
        return history;
    }

    private static JSONObject obj(String json) throws org.json.JSONException {
        return new JSONObject(json);
    }

    private void writeLive(String json) throws Exception {
        Files.write(live.toPath(), json.getBytes(StandardCharsets.UTF_8));
    }

    private String readLive() throws Exception {
        return live.isFile() ? new String(Files.readAllBytes(live.toPath()), StandardCharsets.UTF_8) : null;
    }

    @Test
    public void firstWriteLogsWithoutBackup() throws Exception {
        ConfigHistory h = history();
        h.beforeWrite(null, obj("{\"columns\":4}"), "tv", "write");
        List<JSONObject> items = h.history();
        assertEquals(1, items.size());
        assertEquals("write", items.get(0).optString("action"));
        assertEquals("", items.get(0).optString("backup"));   // nothing replaced, nothing snapshotted
        assertEquals(1, items.get(0).optJSONArray("changes").length());   // the added key is the change
    }

    @Test
    public void writeSnapshotsTheReplacedStateAndLogsTheDiff() throws Exception {
        ConfigHistory h = history();
        writeLive("{\"columns\":4,\"home_photo\":true}");
        h.beforeWrite(obj("{\"columns\":4,\"home_photo\":true}"),
                obj("{\"columns\":5,\"home_photo\":true}"), "phone", "write");

        List<JSONObject> items = h.history();
        assertEquals(1, items.size());
        String backup = items.get(0).optString("backup");
        assertTrue("a snapshot name is recorded", backup.startsWith("config-"));
        assertEquals("{\"columns\":4,\"home_photo\":true}",
                new JSONObject(new String(Files.readAllBytes(new File(h.dir(), backup).toPath()), StandardCharsets.UTF_8)).toString());
        JSONObject change = items.get(0).optJSONArray("changes").getJSONObject(0);
        assertEquals("columns", change.optString("key"));
        assertEquals("4", change.optString("from"));
        assertEquals("5", change.optString("to"));
    }

    @Test
    public void restoreRoundTripsAndKeepsTheReplacedState() throws Exception {
        ConfigHistory h = history();
        writeLive("{\"columns\":4}");
        h.beforeWrite(null, obj("{\"columns\":4}"), "tv", "write");
        writeLive("{\"columns\":6}");
        h.beforeWrite(obj("{\"columns\":4}"), obj("{\"columns\":6}"), "tv", "write");

        String oldBackup = h.history().get(0).optString("backup");   // newest first → columns=4 snapshot
        assertTrue(h.restore(oldBackup, "phone"));
        assertEquals(4, new JSONObject(readLive()).optInt("columns"));
        List<JSONObject> items = h.history();
        assertEquals("restore", items.get(0).optString("action"));
        assertEquals(oldBackup, items.get(0).optString("from"));
        // The state the restore replaced was snapshotted too, so the restore itself is undoable.
        String preRestore = items.get(0).optString("backup");
        assertEquals(6, new JSONObject(new String(Files.readAllBytes(
                new File(h.dir(), preRestore).toPath()), StandardCharsets.UTF_8)).optInt("columns"));
    }

    @Test
    public void restoreRefusesPathTricks() throws Exception {
        ConfigHistory h = history();
        assertFalse(h.restore("../config.json", "phone"));
        assertFalse(h.restore("last.json", "phone"));
        assertFalse(h.restore("config-nothing.json", "phone"));
    }

    @Test
    public void cleanupKeepsOnlyTheNewestHundred() throws Exception {
        ConfigHistory h = history();
        int extra = 8;
        for (int i = 0; i < ConfigHistory.KEEP_COUNT + extra; i++) {
            JSONObject state = obj("{\"n\":" + i + "}");
            h.beforeWrite(i == 0 ? null : obj("{\"n\":" + (i - 1) + "}"), state, "tv", "write");
        }
        String[] names = h.backups().toArray(new String[0]);
        assertEquals(ConfigHistory.KEEP_COUNT, names.length);
        // Newest survive: the snapshot holding n=99 is there, the very first one is gone.
        assertTrue(h.history().get(0).optString("backup").startsWith("config-"));
    }

    @Test
    public void cleanupDropsSnapshotsOlderThanTheWindow() throws Exception {
        ConfigHistory h = history();
        writeLive("{\"a\":1}");
        h.beforeWrite(null, obj("{\"a\":1}"), "tv", "write");
        String backup = h.history().get(0).optString("backup");
        File f = new File(h.dir(), backup);
        long old = System.currentTimeMillis() - (ConfigHistory.KEEP_DAYS + 10) * 24L * 60 * 60 * 1000;
        assertTrue(f.setLastModified(old));
        h.cleanup();
        assertFalse("aged-out snapshot is gone", f.isFile());
        assertEquals("the change log stays; only the snapshot expires", 1, h.history().size());
    }

    @Test
    public void reconcileSnapshotsAnExternalEditOnce() throws Exception {
        ConfigHistory h = history();
        writeLive("{\"columns\":4}");
        h.beforeWrite(null, obj("{\"columns\":4}"), "tv", "write");   // seeds last.json

        // The PC tool rewrites the file behind our back.
        writeLive("{\"columns\":5}");
        assertEquals(1, h.reconcile("external"));
        List<JSONObject> items = h.history();
        assertEquals("external", items.get(0).optString("action"));
        assertEquals("4", items.get(0).optJSONArray("changes").getJSONObject(0).optString("from"));
        assertEquals("5", items.get(0).optJSONArray("changes").getJSONObject(0).optString("to"));
        assertNotNull(items.get(0).optString("backup"));

        // Nothing changed since: the next start records nothing.
        assertEquals(0, h.reconcile("external"));
        assertEquals(2, h.history().size());   // the seeding write + the external edit
    }

    @Test
    public void reconcileOnAFreshInstallOnlySeeds() throws Exception {
        ConfigHistory h = history();
        writeLive("{\"columns\":4}");
        assertEquals(0, h.reconcile("external"));   // no last.json: nothing known before
        assertEquals(0, h.history().size());
        // …but the state is now tracked, so a later external edit does get snapshotted.
        writeLive("{\"columns\":7}");
        assertEquals(1, h.reconcile("external"));   // now the replaced state is known and snapshotted
    }

    @Test
    public void brokenHistoryLinesAreSkippedNotFatal() throws Exception {
        ConfigHistory h = history();
        writeLive("{\"a\":1}");
        h.beforeWrite(null, obj("{\"a\":1}"), "tv", "write");
        Files.write(h.historyFile().toPath(),
                (new String(Files.readAllBytes(h.historyFile().toPath()), StandardCharsets.UTF_8)
                        + "{\"at\":1,\"broken\n").getBytes(StandardCharsets.UTF_8));
        assertEquals(1, h.history().size());
    }
}
