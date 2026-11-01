package com.gathin.tvhome;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Process;
import android.util.Log;

import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

/**
 * The phone-facing maintenance service: a tiny HTTP server inside the launcher process (see
 * SimpleHttp and MaintenanceApi) that lets a phone browser install APKs, manage apps and edit
 * config.json over Wi-Fi — the same work TvInstaller does over adb, without adb.
 *
 * The switch lives in SharedPreferences (it is operational state, not a theme value), the token
 * is generated once and paired into the URL the settings screen shows as a QR code, and the
 * server threads are daemons: the launcher can always die and come back as the home screen, and
 * {@link #ensureStarted} brings the server with it. No adb is involved anywhere.
 */
public final class Maintenance {
    private static final String TAG = "TvHome.Maintenance";

    /** A port above 1024 (no special privilege needed) and away from adb's 5555. */
    static final int PORT = 8355;

    private static final String PREFS = "maintenance";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_TOKEN = "token";

    private static volatile SimpleHttp server;
    /** Hears the system's PACKAGE_ADDED/REMOVED verdicts for the phone page's install/uninstall. */
    private static android.content.BroadcastReceiver results;
    private static Context resultsContext;

    private Maintenance() {
    }

    /** Starts the server when the switch is on; called when the launcher starts. */
    public static void ensureStarted(Context ctx) {
        if (prefs(ctx).getBoolean(KEY_ENABLED, false)) start(ctx.getApplicationContext());
    }

    /** Whether the phone-facing switch is on (the server itself may still be starting). */
    public static boolean isEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ENABLED, false);
    }

    /** Flips the switch and starts or stops the server to match. */
    public static void setEnabled(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply();
        if (on) {
            if (token(ctx) == null) prefs(ctx).edit().putString(KEY_TOKEN, newToken()).apply();
            start(ctx.getApplicationContext());
        } else {
            stop();
        }
    }

    /** The pairing token, or null before the first enable. */
    static String token(Context ctx) {
        String t = prefs(ctx).getString(KEY_TOKEN, null);
        return t == null || t.isEmpty() ? null : t;
    }

    /** The best guess at the TV's LAN address, or null when there is none. */
    static String address() {
        String fallback = null;
        try {
            for (Enumeration<NetworkInterface> it = NetworkInterface.getNetworkInterfaces(); it.hasMoreElements(); ) {
                NetworkInterface nic = it.nextElement();
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) continue;
                for (Enumeration<InetAddress> addrs = nic.getInetAddresses(); addrs.hasMoreElements(); ) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    String s = a.getHostAddress();
                    if (s.startsWith("192.168.")) return s;   // the usual home network shape
                    if (fallback == null) fallback = s;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "address: " + e.getMessage());
        }
        return fallback;
    }

    /** The URL the phone opens, or null when the network or the switch is not there yet. */
    static String url(Context ctx) {
        String ip = address(), t = token(ctx);
        return ip == null || t == null ? null : "http://" + ip + ":" + PORT + "/?t=" + t;
    }

    /** The last install/uninstall event the result receiver saw, as a JSON object (or null). */
    static String lastResult(Context ctx) {
        return prefs(ctx).getString("last_result", null);
    }

    static void noteResult(Context ctx, String json) {
        prefs(ctx).edit().putString("last_result", json).apply();
    }

    // ---------- server lifecycle ----------

    private static void start(Context appCtx) {
        if (server != null) return;
        SimpleHttp next = new SimpleHttp(PORT, new MaintenanceApi(appCtx));
        if (!next.start()) return;   // port busy: a previous instance is still winding down
        server = next;
        Context c = appCtx.getApplicationContext();
        // The installer and uninstaller answer through package broadcasts (the TV confirms on
        // screen; these fire when the user confirms). A replace also fires PACKAGE_REMOVED with
        // EXTRA_REPLACING first — that one is not a verdict.
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REPLACED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addDataScheme("package");
        results = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent i) {
                boolean replacing = i.getBooleanExtra(Intent.EXTRA_REPLACING, false);
                String action = i.getAction();
                if (Intent.ACTION_PACKAGE_REMOVED.equals(action) && replacing) return;
                String kind = Intent.ACTION_PACKAGE_REMOVED.equals(action) ? "uninstall" : "install";
                String pkg = i.getData() == null ? "" : i.getData().getSchemeSpecificPart();
                JSONObject note = new JSONObject();
                try {
                    note.put("kind", kind);
                    note.put("package", pkg);
                    note.put("state", "success");
                    note.put("message", "");
                    note.put("at", System.currentTimeMillis());
                } catch (Exception ignored) {
                }
                noteResult(ctx, note.toString());
            }
        };
        resultsContext = c;
        c.registerReceiver(results, f);
        Log.i(TAG, "maintenance page on " + url(appCtx));
    }

    private static void stop() {
        SimpleHttp s = server;
        server = null;
        if (s != null) s.stop();
        if (results != null && resultsContext != null) {
            try {
                resultsContext.unregisterReceiver(results);
            } catch (Exception ignored) {
            }
        }
        results = null;
        resultsContext = null;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String newToken() {
        java.security.SecureRandom r = new java.security.SecureRandom();
        StringBuilder b = new StringBuilder(12);
        for (int i = 0; i < 12; i++) b.append("0123456789abcdef".charAt(r.nextInt(16)));
        return b.toString();
    }

    /** Kills the process the way SettingsActivity.restartHome does; the response is already out. */
    static void restartHome(Context ctx) {
        ctx.getApplicationContext().startActivity(new Intent(ctx, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        Process.killProcess(Process.myPid());
    }
}
