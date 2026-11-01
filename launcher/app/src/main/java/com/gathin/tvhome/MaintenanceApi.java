package com.gathin.tvhome;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What the maintenance page can ask the TV to do (SimpleHttp routes here). Same jobs as the PC
 * tool over adb, minus the shell-only ones: list, launch and uninstall apps; upload and install
 * an APK (the TV shows the system confirmation dialog); read, replace or reset config.json;
 * upload or delete the wallpaper; restart the home screen. Uninstalls and installs go through
 * the system UI with the remote, so nothing here needs a privileged permission.
 *
 * Every /api request must carry the pairing token (Maintenance), and anything shaped like a
 * package name is checked before it is ever resolved.
 */
final class MaintenanceApi implements SimpleHttp.Handler {
    private static final String TAG = "TvHome.MaintApi";

    /** Matches what a package name may look like; anything else never reaches the PackageManager. */
    private static final String PKG_RE = "^[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+$";

    private static final long MAX_CONFIG = 64 * 1024;      // Config.read() caps the file at the same size
    private static final long MAX_WALLPAPER = 25 * 1024 * 1024;
    private static final long MAX_APK = 1536 * 1024 * 1024;

    /** Never uninstallable from here: the system core, the TV's settings, any other home screen. */
    private static final Set<String> PROTECTED = new HashSet<>(List.of(
            "android", "com.android.systemui", "com.android.settings",
            "com.android.tv.settings", "com.xiaomi.mitv.settings"));

    private final Context ctx;
    private final PackageManager pm;
    private final SettingsOverlay overlay;

    /** The apps answer, briefly cached: a full label pass over the package list costs ~0.1 s. */
    private final AtomicReference<Cached> appsCache = new AtomicReference<>();

    MaintenanceApi(Context appCtx) {
        ctx = appCtx;
        pm = ctx.getPackageManager();
        overlay = new SettingsOverlay(ctx);
        overlay.source = "phone";
    }

    private static final class Cached {
        final String json;
        final long at;

        Cached(String json) {
            this.json = json;
            this.at = System.currentTimeMillis();
        }
    }

    @Override
    public SimpleHttp.Resp handle(SimpleHttp.Req req) throws Exception {
        String path = req.path;
        if (!path.startsWith("/api/")) return path.equals("/") ? asset("web/index.html", "text/html; charset=utf-8")
                : path.equals("/app.js") ? asset("web/app.js", "application/javascript; charset=utf-8")
                : path.equals("/style.css") ? asset("web/style.css", "text/css; charset=utf-8")
                : SimpleHttp.Resp.json(404, "{\"ok\":false,\"error\":\"not found\"}");

        // Icons come in through <img> tags, which cannot send headers; the token rides in the query.
        if (req.method.equals("GET") && path.startsWith("/api/icon/"))
            return icon(path.substring("/api/icon/".length()));

        // The pairing token: wherever the QR code leads, everything under /api requires it.
        String token = req.params.get("t");
        if (token == null) token = req.header("x-token");
        if (token == null || !token.equals(Maintenance.token(ctx)))
            return SimpleHttp.Resp.json(401, "{\"ok\":false,\"error\":\"token mismatch\"}");

        switch (req.method + " " + path) {
            case "GET /api/status": return status();
            case "GET /api/apps": return apps();
            case "POST /api/apps/launch": return launch(req);
            case "POST /api/apps/uninstall": return uninstall(req);
            case "PUT /api/install": return install(req);
            case "GET /api/install/last": return lastResult();
            case "GET /api/config": return configGet();
            case "PUT /api/config": return configPut(req);
            case "DELETE /api/config": return configReset();
            case "GET /api/config/history": return configHistory();
            case "POST /api/config/restore": return configRestore(req);
            case "PUT /api/wallpaper": return wallpaperPut(req);
            case "DELETE /api/wallpaper": return wallpaperDelete();
            case "POST /api/home/restart": return delayed(() -> Maintenance.restartHome(ctx),
                    "{\"ok\":true,\"note\":\"home restarting\"}");
            case "POST /api/service/stop": return delayed(() -> Maintenance.setEnabled(ctx, false),
                    "{\"ok\":true,\"note\":\"maintenance service stopping\"}");
            default: return SimpleHttp.Resp.json(404, "{\"ok\":false,\"error\":\"not found\"}");
        }
    }

    private interface Later {
        void run();
    }

    /** Answers first, then acts: a restart or a stop must not tear down this very exchange. */
    private static SimpleHttp.Resp delayed(Later action, String answer) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
            }
            try {
                action.run();
            } catch (Exception e) {
                Log.w(TAG, "delayed action: " + e);
            }
        }, "maint-after");
        t.setDaemon(true);
        t.start();
        return SimpleHttp.Resp.json(200, answer);
    }

    // ---------- status and apps ----------

    private SimpleHttp.Resp status() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("app", "CleanXiaomiTV");
        o.put("version", version());
        o.put("model", Build.MODEL);
        o.put("android", Build.VERSION.RELEASE);
        o.put("ip", Maintenance.address());
        o.put("port", Maintenance.PORT);
        o.put("url", Maintenance.url(ctx));
        o.put("config_path", overlay.path());
        File wallpaper = wallpaperFile();
        o.put("wallpaper", wallpaper != null && wallpaper.isFile());
        o.put("overlay", overlay.hasAny());
        // False until the one-time switch in the TV's settings is on; the page tells the user.
        o.put("can_install", pm.canRequestPackageInstalls());
        return SimpleHttp.Resp.json(200, o.toString());
    }

    private String version() {
        try {
            return pm.getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    private SimpleHttp.Resp apps() throws Exception {
        Cached c = appsCache.get();
        if (c != null && System.currentTimeMillis() - c.at < 5_000)
            return SimpleHttp.Resp.json(200, c.json);
        Set<String> homes = new HashSet<>();
        for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0))
            if (ri.activityInfo != null) homes.add(ri.activityInfo.packageName);
        Set<String> launchable = new HashSet<>();
        for (android.content.pm.ResolveInfo ri : TvApps.launchables(ctx, true))
            if (ri.activityInfo != null) launchable.add(ri.activityInfo.packageName);

        JSONArray list = new JSONArray();
        for (PackageInfo pi : pm.getInstalledPackages(PackageManager.GET_META_DATA)) {
            ApplicationInfo ai = pi.applicationInfo;
            if (ai == null) continue;
            String pkg = pi.packageName;
            JSONObject a = new JSONObject();
            try {
                a.put("package", pkg);
                CharSequence label = ai.loadLabel(pm);
                a.put("label", label == null ? pkg : label.toString());
                a.put("version", pi.versionName == null ? "" : pi.versionName);
                a.put("version_code", pi.versionCode);
                a.put("system", (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
                a.put("disabled", isDisabled(pkg));
                a.put("launchable", launchable.contains(pkg));
                a.put("protected", isProtected(pkg, homes));
                list.put(a);
            } catch (Exception skipped) {
                Log.w(TAG, "app entry " + pkg + ": " + skipped.getMessage());
            }
        }
        // By name; the same order the settings pickers use.
        List<JSONObject> rows = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) rows.add(list.optJSONObject(i));
        rows.sort((x, y) -> String.valueOf(x.optString("label")).compareToIgnoreCase(
                String.valueOf(y.optString("label"))));
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("apps", new JSONArray(rows));
        String json = out.toString();
        appsCache.set(new Cached(json));
        return SimpleHttp.Resp.json(200, json);
    }

    private boolean isDisabled(String pkg) {
        switch (pm.getApplicationEnabledSetting(pkg)) {
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED:
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER:
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED:
                return true;
            default:
                return false;
        }
    }

    private boolean isProtected(String pkg, Set<String> homes) {
        return pkg.equals(ctx.getPackageName()) || PROTECTED.contains(pkg) || homes.contains(pkg)
                || pkg.endsWith(".systemui");   // any SystemUI flavour
    }

    private SimpleHttp.Resp launch(SimpleHttp.Req req) throws Exception {
        String body = new String(req.readBody(1024), StandardCharsets.UTF_8).trim();
        String name = new JSONObject(body.isEmpty() ? "{}" : body).optString("package", "").trim();
        if (!name.matches(PKG_RE)) return SimpleHttp.Resp.json(400, "{\"ok\":false,\"error\":\"bad package name\"}");
        Intent intent = pm.getLaunchIntentForPackage(name);
        if (intent == null) intent = pm.getLeanbackLaunchIntentForPackage(name);
        if (intent == null) return SimpleHttp.Resp.json(404, "{\"ok\":false,\"error\":\"not launchable\"}");
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(intent);
        return SimpleHttp.Resp.json(200, "{\"ok\":true}");
    }

    private SimpleHttp.Resp uninstall(SimpleHttp.Req req) throws Exception {
        String body = new String(req.readBody(1024), StandardCharsets.UTF_8).trim();
        String pkg = new JSONObject(body.isEmpty() ? "{}" : body).optString("package", "").trim();
        if (!pkg.matches(PKG_RE)) return SimpleHttp.Resp.json(400, "{\"ok\":false,\"error\":\"bad package name\"}");
        Set<String> homes = new HashSet<>();
        for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0))
            if (ri.activityInfo != null) homes.add(ri.activityInfo.packageName);
        if (isProtected(pkg, homes))
            return SimpleHttp.Resp.json(403, "{\"ok\":false,\"error\":\"protected package\"}");
        // The classic uninstaller screen: same reasoning as the install flow above.
        Intent it = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(it);
        } catch (Exception e) {
            return SimpleHttp.Resp.json(500, "{\"ok\":false,\"error\":\"no uninstaller screen on this TV\"}");
        }
        return SimpleHttp.Resp.json(200, "{\"ok\":true,\"note\":\"confirm on the TV\"}");
    }

    // ---------- installing an APK ----------

    /**
     * Hands the uploaded APK to the system installer's own screen — the same path a USB stick
     * takes, which this TV's ROM demonstrably supports. The PackageInstaller API was tried first:
     * its commit seals the session and then this ROM never dispatches the user-action dialog nor
     * any status callback (sessions sit sealed forever), so the installer screen it is.
     */
    private SimpleHttp.Resp install(SimpleHttp.Req req) throws Exception {
        if (!pm.canRequestPackageInstalls())
            return SimpleHttp.Resp.json(403, "{\"ok\":false,\"error\":\"allow unknown apps for this launcher in the TV settings first\"}");
        String name = req.params.get("name");
        if (name == null || !name.matches("[A-Za-z0-9 ._\\-]{1,120}")) name = "app.apk";
        File dir = new File(ctx.getCacheDir(), "install");
        dir.mkdirs();
        File apk = new File(dir, "maintenance.apk");
        try (OutputStream out = new FileOutputStream(apk)) {
            req.streamBody(out, MAX_APK);
        }
        if (apk.length() == 0) return SimpleHttp.Resp.json(400, "{\"ok\":false,\"error\":\"empty upload\"}");
        android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(ctx,
                ctx.getPackageName() + ".apk", apk);
        Intent it = new Intent(Intent.ACTION_VIEW);
        it.setDataAndType(uri, "application/vnd.android.package-archive");
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            ctx.startActivity(it);
        } catch (Exception e) {
            return SimpleHttp.Resp.json(500, "{\"ok\":false,\"error\":\"no installer screen on this TV\"}");
        }
        JSONObject note = new JSONObject();
        note.put("kind", "install");
        note.put("package", name);
        note.put("state", "waiting");
        note.put("message", "");
        note.put("at", System.currentTimeMillis());
        Maintenance.noteResult(ctx, note.toString());
        return SimpleHttp.Resp.json(200, "{\"ok\":true,\"note\":\"confirm on the TV\"}");
    }

    private SimpleHttp.Resp lastResult() {
        String r = Maintenance.lastResult(ctx);
        return SimpleHttp.Resp.json(200, r == null ? "{\"ok\":true,\"result\":null}"
                : "{\"ok\":true,\"result\":" + r + "}");
    }

    // ---------- the theme file (config.json) ----------

    private SimpleHttp.Resp configGet() throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("path", overlay.path());
        out.put("exists", overlay.hasAny());
        File wallpaper = wallpaperFile();
        out.put("wallpaper", wallpaper != null && wallpaper.isFile());
        out.put("config", overlay.read());
        return SimpleHttp.Resp.json(200, out.toString());
    }

    private SimpleHttp.Resp configPut(SimpleHttp.Req req) throws Exception {
        JSONObject body;
        try {
            body = new JSONObject(new String(req.readBody(MAX_CONFIG), StandardCharsets.UTF_8));
        } catch (org.json.JSONException bad) {
            return SimpleHttp.Resp.json(400, "{\"ok\":false,\"error\":\"body must be a JSON object\"}");
        }
        if (!overlay.replaceAll(body))
            return SimpleHttp.Resp.json(500, "{\"ok\":false,\"error\":\"could not write the theme file\"}");
        return SimpleHttp.Resp.json(200, "{\"ok\":true,\"note\":\"restart the home screen to apply\"}");
    }

    private SimpleHttp.Resp configReset() {
        if (!overlay.clear())
            return SimpleHttp.Resp.json(500, "{\"ok\":false,\"error\":\"could not delete the theme file\"}");
        return SimpleHttp.Resp.json(200, "{\"ok\":true,\"note\":\"defaults restored and applied\"}");
    }

    /** The recorded changes, newest first — the phone page lists and restores from these. */
    private SimpleHttp.Resp configHistory() throws Exception {
        JSONArray items = new JSONArray();
        ConfigHistory h = overlay.history();
        if (h != null) for (JSONObject it : h.history()) items.put(it);
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("items", items);
        return SimpleHttp.Resp.json(200, out.toString());
    }

    private SimpleHttp.Resp configRestore(SimpleHttp.Req req) throws Exception {
        String body = new String(req.readBody(1024), StandardCharsets.UTF_8).trim();
        String backup = new JSONObject(body.isEmpty() ? "{}" : body).optString("backup", "").trim();
        ConfigHistory h = overlay.history();
        if (h == null || !h.restore(backup, "phone"))
            return SimpleHttp.Resp.json(400, "{\"ok\":false,\"error\":\"no such backup\"}");
        MainActivity.reapply();
        return SimpleHttp.Resp.json(200, "{\"ok\":true,\"note\":\"restored and applied\"}");
    }

    /** An app's launcher icon as PNG, cached on disk; <img> tags cannot send the token header. */
    private SimpleHttp.Resp icon(String pkg) {
        if (!pkg.matches(PKG_RE)) return SimpleHttp.Resp.json(400, "{\"ok\":false,\"error\":\"bad package name\"}");
        File cache = new File(new File(ctx.getCacheDir(), "icons"), pkg + ".png");
        byte[] png = readIconCache(cache);
        if (png == null) {
            Drawable d;
            try {
                d = pm.getApplicationIcon(pkg);
            } catch (Exception e) {
                return SimpleHttp.Resp.json(404, "{\"ok\":false,\"error\":\"no such app\"}");
            }
            int size = 128;
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            d.setBounds(0, 0, size, size);
            d.draw(canvas);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
            png = out.toByteArray();
            cache.getParentFile().mkdirs();
            try (java.io.FileOutputStream f = new java.io.FileOutputStream(cache)) {
                f.write(png);
            } catch (Exception ignored) {
            }
        }
        return SimpleHttp.Resp.bytes(200, "image/png", png);
    }

    private static byte[] readIconCache(File f) {
        if (!f.isFile()) return null;
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            return buf;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- the wallpaper ----------

    private File wallpaperFile() {
        File dir = Config.dir(ctx);
        return dir == null ? null : new File(dir, Config.WALLPAPER_NAME);
    }

    private SimpleHttp.Resp wallpaperPut(SimpleHttp.Req req) throws Exception {
        File dir = Config.dir(ctx);
        if (dir == null) return SimpleHttp.Resp.json(500, "{\"ok\":false,\"error\":\"no external storage\"}");
        File target = new File(dir, Config.WALLPAPER_NAME);
        File tmp = new File(dir, Config.WALLPAPER_NAME + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            req.streamBody(out, MAX_WALLPAPER);
        }
        // Only images the launcher can actually decode get to replace the old one.
        try (InputStream in = new FileInputStream(tmp)) {
            BitmapFactory.Options dims = new BitmapFactory.Options();
            dims.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(in, null, dims);
            if (dims.outWidth <= 0 || dims.outHeight <= 0) {
                tmp.delete();
                return SimpleHttp.Resp.json(400, "{\"ok\":false,\"error\":\"not a decodable image\"}");
            }
        } catch (Exception e) {
            tmp.delete();
            throw e;
        }
        java.nio.file.Files.move(tmp.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        // An uploaded wallpaper that config.json had switched off should show up.
        if (Boolean.FALSE.equals(overlay.read().opt("wallpaper"))) overlay.put("wallpaper", true);
        MainActivity.reapplySoon();
        return SimpleHttp.Resp.json(200, "{\"ok\":true,\"note\":\"wallpaper applied\"}");
    }

    private SimpleHttp.Resp wallpaperDelete() {
        File f = wallpaperFile();
        if (f != null && f.isFile() && !f.delete())
            return SimpleHttp.Resp.json(500, "{\"ok\":false,\"error\":\"could not delete the wallpaper\"}");
        return SimpleHttp.Resp.json(200, "{\"ok\":true}");
    }

    // ---------- helpers ----------

    private SimpleHttp.Resp asset(String name, String type) {
        try (InputStream in = ctx.getAssets().open(name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return SimpleHttp.Resp.bytes(200, type, out.toByteArray());
        } catch (Exception e) {
            return SimpleHttp.Resp.json(404, "{\"ok\":false,\"error\":\"page not built in\"}");
        }
    }

    private static String sanitize(String s) {
        return s == null ? "" : s.replaceAll("[\"\\\\\\r\\n]", " ");
    }
}
