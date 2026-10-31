package com.gathin.tvhome;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

/**
 * The config.json overlay the Settings screen writes (SettingsOverlay). Plain JVM tests: the file
 * logic is java.io and org.json, with android.jar's stubbed org.json shadowed by the real artifact.
 */
public class SettingsOverlayTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private File path;
    private SettingsOverlay overlay;

    private SettingsOverlay overlay() throws Exception {
        path = new File(folder.newFolder(), Config.FILE_NAME);
        overlay = new SettingsOverlay(path);
        return overlay;
    }

    @Test
    public void readOnMissingFileIsEmpty() throws Exception {
        SettingsOverlay o = overlay();
        assertEquals(0, o.read().length());
        assertFalse(o.hasAny());
        assertEquals(path.getAbsolutePath(), o.path());
    }

    @Test
    public void putRoundTripsAndKeepsOtherKeys() throws Exception {
        SettingsOverlay o = overlay();
        assertTrue(o.put("columns", 6));
        assertTrue(o.put("home_prayer", false));
        JSONObject json = o.read();
        assertEquals(6, json.getInt("columns"));
        assertFalse(json.getBoolean("home_prayer"));
        assertTrue(o.hasAny());
    }

    @Test
    public void putListWritesAnArray() throws Exception {
        SettingsOverlay o = overlay();
        assertTrue(o.putList("dock_apps", Arrays.asList("a.b.c", "d.e.f")));
        JSONArray a = o.read().getJSONArray("dock_apps");
        assertEquals(2, a.length());
        assertEquals("a.b.c", a.getString(0));
        assertEquals("d.e.f", a.getString(1));
    }

    @Test
    public void removeKeepsOtherKeys() throws Exception {
        SettingsOverlay o = overlay();
        o.put("columns", 6);
        o.put("grid_columns", 5);
        assertTrue(o.remove("columns"));
        JSONObject json = o.read();
        assertFalse(json.has("columns"));
        assertEquals(5, json.getInt("grid_columns"));
        // Removing a key that is not there, or a file that is not there, is already done.
        assertTrue(o.remove("no_such_key"));
        assertTrue(new SettingsOverlay(new File(folder.getRoot(), "absent.json")).remove("columns"));
    }

    @Test
    public void windowsBomIsStrippedOnRead() throws Exception {
        SettingsOverlay o = overlay();
        o.put("columns", 6);
        byte[] body = Files.readAllBytes(path.toPath());
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] both = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, both, 0, bom.length);
        System.arraycopy(body, 0, both, bom.length, body.length);
        Files.write(path.toPath(), both);
        assertEquals(6, o.read().getInt("columns"));
    }

    @Test
    public void corruptFileIsIsolatedAndOverwritten() throws Exception {
        SettingsOverlay o = overlay();
        Files.write(path.toPath(), "{\"columns\": ".getBytes(StandardCharsets.UTF_8));
        assertEquals(0, o.read().length());
        assertTrue(o.put("columns", 6));
        assertEquals(6, o.read().getInt("columns"));
    }

    @Test
    public void writeIsPrettyPrintedAndLeavesNoTmp() throws Exception {
        SettingsOverlay o = overlay();
        o.put("columns", 6);
        o.put("grid_columns", 5);
        String text = new String(Files.readAllBytes(path.toPath()), StandardCharsets.UTF_8);
        // Two entries force the indented form (a single entry fits on one line); key order is not defined.
        assertTrue(text.startsWith("{\n  \""));
        assertTrue(text.contains("\"columns\": 6"));
        assertTrue(text.contains("\"grid_columns\": 5"));
        String[] names = path.getParentFile().list();
        assertEquals(1, names.length);
        assertEquals(Config.FILE_NAME, names[0]);
    }

    @Test
    public void clearRemovesTheOverlay() throws Exception {
        SettingsOverlay o = overlay();
        o.put("columns", 6);
        assertTrue(o.clear());
        assertFalse(path.exists());
        assertFalse(o.hasAny());
        assertEquals(0, o.read().length());
        assertTrue(o.clear());   // clearing what is already gone still succeeds
    }
}
