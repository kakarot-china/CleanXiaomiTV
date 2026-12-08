package com.gathin.tvhome;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;




import android.os.Bundle;
import android.os.Process;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;


import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * The launcher's own settings screen: reached from the TV's system Settings (this activity answers the
 * leanback settings intent) and from the Settings menu on the home screen.
 *
 * Every value goes into config.json, the same overlay a pushed theme writes (themes/README.md), so
 * whatever else is in that file is kept, values survive an APK update, and Reset — which deletes the
 * file — undoes them all. There is nothing to type here: a TV rarely has a keyboard, so each value is
 * picked from a list of good answers and each switch is flipped with OK.
 *
 * Changes apply the next time the home screen starts; "Restart home screen" at the bottom does it now.
 */
public final class SettingsActivity extends Activity {
    /** Tells the home screen to open its dock editor, for the row that hands the owner over to it. */
    static final String EXTRA_OPEN_DOCK_EDITOR = "open_dock_editor";

    private static final int TOGGLE = 0, PICK = 1, ACTION = 2, INFO = 3;

    /** The value standing for "not set" in res/values/arrays.xml, where an empty item upsets aapt. */
    private static final String SENTINEL = "none";

    private final List<Category> cats = new ArrayList<>();
    private Config cfg;
    private SettingsOverlay overlay;
    private RecyclerView catList;
    private RecyclerView rowList;
    private TextView catTitle;
    private TextView hint;
    private int current = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        catList = findViewById(R.id.categories);
        rowList = findViewById(R.id.rows);
        catTitle = findViewById(R.id.categoryTitle);
        hint = findViewById(R.id.hint);
        ((TextView) findViewById(R.id.heading)).setText(R.string.theme_settings_title);

        overlay = new SettingsOverlay(this);
        build();

        catList.setLayoutManager(new LinearLayoutManager(this));
        catList.setItemAnimator(null);
        catList.setAdapter(new CatAdapter());

        rowList.setLayoutManager(new LinearLayoutManager(this));
        rowList.setItemAnimator(null);
        showCategory(0);

        TextView subtitle = findViewById(R.id.subtitle);
        String path = overlay.path();
        subtitle.setText(path == null ? getString(R.string.theme_no_storage)
                : getString(R.string.theme_overlay_path, path));
        hint.setText(R.string.theme_hint_idle);
        // The rows exist only after the first layout pass, so ask then; RecyclerView itself
        // cannot take focus, and starting with no focus means one dead arrow press.
        catList.post(() -> {
            View target = catList.getLayoutManager().findViewByPosition(current);
            (target != null ? target : catList).requestFocus();
        });
    }

    /**
     * Left and Right move between the two columns. Up and Down stay inside the column they are in:
     * at the edge of a list that fits the screen, Android's own focus search flings the focus out —
     * from the last row of most categories it used to land on the left column (the screensaver list,
     * tall enough to scroll, was the only one that kept the focus to itself). So the key is swallowed
     * there and the focus stays put; everything else is the columns' own business.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            View focused = getCurrentFocus();
            boolean inRows = focused != null && isDescendant(rowList, focused);
            if (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_LEFT && inRows) {
                View target = catList.getLayoutManager().findViewByPosition(current);
                (target != null ? target : catList).requestFocus();
                return true;
            }
            if (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_RIGHT && !inRows) {
                View target = rowList.getLayoutManager().findViewByPosition(0);
                (target != null ? target : rowList).requestFocus();
                return true;
            }
            if (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP
                    || event.getKeyCode() == KeyEvent.KEYCODE_DPAD_DOWN) {
                RecyclerView column = null;
                if (inRows) column = rowList;
                else if (focused != null && isDescendant(catList, focused)) column = catList;
                if (column != null && atEdge(column, focused, event.getKeyCode())) return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /** True when `focused` is the first item (for Up) or the last one (for Down) of `list`. */
    private static boolean atEdge(RecyclerView list, View focused, int keyCode) {
        View item = list.findContainingItemView(focused);
        int position = item == null ? RecyclerView.NO_POSITION : list.getChildAdapterPosition(item);
        if (position == RecyclerView.NO_POSITION) return false;
        boolean down = keyCode == KeyEvent.KEYCODE_DPAD_DOWN;
        return down ? position == list.getAdapter().getItemCount() - 1 : position == 0;
    }

    private static boolean isDescendant(ViewGroup parent, View child) {
        for (View p = child; p != null; p = p.getParent() instanceof View ? (View) p.getParent() : null) {
            if (p == parent) return true;
        }
        return false;
    }

    // ---------- the settings themselves ----------

    private void build() {
        cfg = Config.load(this);
        cats.clear();

        List<Item> look = new ArrayList<>();
        look.add(toggle("home_photo", R.string.set_home_photo, R.string.set_home_photo_hint, cfg.homePhoto));
        look.add(pick(getString(R.string.set_background), getString(R.string.set_background_hint),
                getResources().getStringArray(R.array.background_colors),
                getResources().getStringArray(R.array.background_color_labels),
                String.format("#%06X", cfg.backgroundColor & 0xFFFFFF), answer -> {
                    overlay.put("background_color", answer[0]);
                    return answer[0];
                }));
        look.add(toggle("icon_tile_banners", R.string.set_icon_tiles, R.string.set_icon_tiles_hint,
                cfg.iconTileBanners));
        look.add(choice("icon_tile_fill", R.string.set_icon_fill, R.string.set_icon_fill_hint,
                R.array.icon_tile_fill_values, String.valueOf(cfg.iconTileFill), "%s%%", null));
        look.add(toggle("module_cards", R.string.set_module_cards, R.string.set_module_cards_hint, cfg.moduleCards));
        cats.add(new Category(getString(R.string.cat_appearance), look));

        List<Item> apps = new ArrayList<>();
        apps.add(toggle("include_phone_apps", R.string.set_phone_apps, R.string.set_phone_apps_hint,
                cfg.includePhoneApps));
        apps.add(toggle("show_home_settings_shortcut", R.string.set_home_shortcut, R.string.set_home_shortcut_hint,
                cfg.showHomeSettingsShortcut));
        apps.add(appPick(R.string.set_live_tv, R.string.set_live_tv_hint, cfg.liveTvPackage, answer -> {
            overlay.put("live_tv_package", answer[0]);
            return answer[0];
        }));
        apps.add(hiddenPick());
        apps.add(action(R.string.edit_dock, R.string.set_dock_hint, this::openDockEditor));
        cats.add(new Category(getString(R.string.cat_apps), apps));

        List<Item> layout = new ArrayList<>();
        layout.add(choice("columns", R.string.set_columns, R.string.set_columns_hint,
                R.array.columns_values, String.valueOf(cfg.columns), null, null));
        layout.add(choice("grid_columns", R.string.set_grid_columns, R.string.set_grid_columns_hint,
                R.array.grid_columns_values, String.valueOf(cfg.gridColumns), null, null));
        layout.add(choice("rows_below_dock", R.string.set_rows_below, R.string.set_rows_below_hint,
                R.array.rows_below_dock_values, String.valueOf(cfg.rowsBelowDock), null, null));
        cats.add(new Category(getString(R.string.cat_layout), layout));

        List<Item> dream = new ArrayList<>();
        dream.add(toggle("dream_photos", R.string.set_dream_photos, R.string.set_dream_photos_hint, cfg.dreamPhotos));
        dream.add(toggle("shamsi_date", R.string.set_shamsi, R.string.set_shamsi_hint, cfg.shamsiDate));
        dream.add(menuToggle(Config.HOME_PRAYER, R.string.toggle_home_prayer, cfg.homePrayer));
        dream.add(menuToggle(Config.DREAM_PRAYER, R.string.toggle_dream_prayer, cfg.dreamPrayer));
        dream.add(menuToggle(Config.DREAM_ATHKAR, R.string.toggle_dream_athkar, cfg.dreamAthkar));
        dream.add(menuToggle(Config.DREAM_ANALOG, R.string.toggle_dream_analog, cfg.dreamAnalog));
        dream.add(choice("prayer_method", R.string.set_prayer_method, R.string.set_prayer_method_hint,
                R.array.prayer_methods, String.valueOf(cfg.prayerMethod), null,
                getResources().getStringArray(R.array.prayer_methods_labels)));
        cats.add(new Category(getString(R.string.cat_dream), dream));

        List<Item> place = new ArrayList<>();
        place.add(weatherPick());
        place.add(appPick(R.string.set_vpn_app, R.string.set_vpn_app_hint, cfg.vpnApp, answer -> {
            overlay.put("vpn_app", answer[0]);
            return answer[0];
        }));
        cats.add(new Category(getString(R.string.cat_place), place));

        List<Item> maint = new ArrayList<>();
        maint.add(maintenanceToggle());
        maint.add(action(R.string.maint_qr, R.string.maint_qr_hint, () -> QrDialog.show(this)));
        maint.add(action(R.string.maint_history, R.string.maint_history_hint, this::showHistoryDialog));
        cats.add(new Category(getString(R.string.cat_maintenance), maint));

        List<Item> about = new ArrayList<>();
        about.add(action(R.string.maint_apply, R.string.maint_apply_hint,
                () -> {
                    MainActivity.reapply();
                    Toast.makeText(this, R.string.maint_applied, Toast.LENGTH_SHORT).show();
                }));
        about.add(action(R.string.theme_reset, R.string.theme_reset_hint, this::reset));
        String path = overlay.path();
        about.add(new Item(INFO, getString(R.string.set_overlay),
                path == null ? getString(R.string.theme_no_storage) : path, ""));
        cats.add(new Category(getString(R.string.cat_about), about));
    }

    // ---------- row builders ----------

    private Item toggle(String key, int title, int summary, boolean on) {
        String text = summary == 0 ? null : getString(summary);
        Item it = new Item(TOGGLE, getString(title), text, String.valueOf(on));
        refresh(it);
        it.onPick = answer -> {
            boolean next = Boolean.parseBoolean(answer[0]);
            overlay.put(key, next);
            // These four are also switched from the home screen's Settings menu, which is read last.
            if (key.equals(Config.HOME_PRAYER) || key.equals(Config.DREAM_PRAYER)
                    || key.equals(Config.DREAM_ATHKAR) || key.equals(Config.DREAM_ANALOG)) {
                Config.setToggle(this, key, next);
            }
            it.raw = String.valueOf(next);
            return it.raw;
        };
        return it;
    }

    /** The four screensaver switches the home screen's own Settings menu also turns over. */
    private Item menuToggle(String key, int title, boolean on) {
        Item it = toggle(key, title, 0, on);
        it.summary = getString(R.string.set_menu_too_hint);
        return it;
    }

    /** One value out of a list of numbers; `labels` replaces the numbers on screen when given. */
    private Item choice(String key, int title, int summary, int valuesRes, String raw, String suffix,
                        String[] labels) {
        String[] values = getResources().getStringArray(valuesRes);
        String[] shown = labels != null ? labels : values;
        Item it = new Item(PICK, getString(title), getString(summary), raw);
        it.choices = values;
        it.labels = shown;
        it.suffix = suffix;
        refresh(it);
        it.onPick = answer -> {
            // Config reads these keys as numbers only, so hold on to the number and not its text.
            try {
                overlay.put(key, Integer.parseInt(answer[0].trim()));
            } catch (NumberFormatException ignored) {
                overlay.put(key, answer[0]);
            }
            it.raw = answer[0];
            return answer[0];
        };
        return it;
    }

    private Item pick(String title, String summary, String[] choices, String[] labels, String raw, Pick pick) {
        Item it = new Item(PICK, title, summary, raw);
        it.choices = choices;
        it.labels = labels;
        refresh(it);
        it.onPick = answer -> {
            String shown = pick.save(answer);
            it.raw = answer[0];
            return shown;
        };
        return it;
    }

    /** Pick an installed app, or nothing: used for the Live TV app and the VPN app. */
    private Item appPick(int title, int summary, String current, Pick pick) {
        List<App> list = installedApps();
        String[] pkgs = new String[list.size() + 1];
        String[] labels = new String[list.size() + 1];
        pkgs[0] = "";
        labels[0] = getString(R.string.set_none);
        for (int i = 0; i < list.size(); i++) {
            pkgs[i + 1] = list.get(i).pkg;
            labels[i + 1] = list.get(i).label;
        }
        Item it = pick(getString(title), getString(summary), pkgs, labels, current, pick);
        if (it.display.isEmpty()) it.display = getResources().getString(R.string.set_none);
        return it;
    }

    /** Any number of apps kept off the home screen; the same list as config.xml's hidden_apps. */
    private Item hiddenPick() {
        List<App> list = installedApps();
        String[] pkgs = new String[list.size()];
        String[] labels = new String[list.size()];
        boolean[] checked = new boolean[list.size()];
        for (int i = 0; i < list.size(); i++) {
            pkgs[i] = list.get(i).pkg;
            labels[i] = list.get(i).label;
            checked[i] = cfg.hiddenApps.contains(pkgs[i]);
        }
        Item it = new Item(PICK, getString(R.string.set_hidden), getString(R.string.set_hidden_hint), "");
        it.choices = pkgs;
        it.labels = labels;
        it.multi = true;
        it.picked = checked;
        it.display = hiddenCount(count(checked));
        it.onPick = answer -> {
            List<String> keep = new ArrayList<>();
            for (String p : answer) if (!p.isEmpty()) keep.add(p);
            overlay.putList("hidden_apps", keep);
            return "";      // refreshed below from what is ticked
        };
        it.onSaved = () -> hiddenCount(count(it.picked));
        return it;
    }

    /** A weather place: three keys at once, because a name only means something with its coordinates. */
    private Item weatherPick() {
        String[] places = getResources().getStringArray(R.array.weather_places);
        String[] lats = getResources().getStringArray(R.array.weather_latitudes);
        String[] lons = getResources().getStringArray(R.array.weather_longitudes);
        String[] labels = places.clone();
        labels[0] = getString(R.string.set_none);
        Item it = new Item(PICK, getString(R.string.set_weather), getString(R.string.set_weather_hint),
                cfg.weatherLatitude);
        it.choices = lats;
        it.labels = labels;
        it.display = cfg.weatherPlace.isEmpty() ? getString(R.string.set_none) : cfg.weatherPlace;
        it.onPick = answer -> {
            if (answer.length == 0) return it.display;
            int i = indexOf(lats, answer[0]);
            if (i < 0) return it.display;
            // Three keys, one write: the history shows one "weather place" change, not three.
            JSONObject batch = new JSONObject();
            try {
                batch.put("weather_latitude", blank(lats[i]));
                batch.put("weather_longitude", blank(lons[i]));
                batch.put("weather_place", blank(places[i]));
            } catch (Exception ignored) {
            }
            overlay.putAll(batch);
            return SENTINEL.equals(places[i]) ? getString(R.string.set_none) : places[i];
        };
        return it;
    }

    /** The preset that means "nothing set": empty longitude hides the weather line again. */
    private static String blank(String value) {
        return SENTINEL.equals(value) ? "" : value;
    }

    /** The recorded changes, newest first; picking one restores it (the current state is kept). */
    private void showHistoryDialog() {
        if (overlay.history() == null) {
            Toast.makeText(this, R.string.theme_no_storage, Toast.LENGTH_LONG).show();
            return;
        }
        List<JSONObject> items = overlay.history().history();
        if (items.isEmpty()) {
            Toast.makeText(this, R.string.maint_no_history, Toast.LENGTH_LONG).show();
            return;
        }
        java.text.SimpleDateFormat day =
                new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault());
        String[] labels = new String[items.size()];
        for (int i = 0; i < items.size(); i++) {
            JSONObject it = items.get(i);
            String when = it.optLong("at") > 0 ? day.format(new java.util.Date(it.optLong("at"))) : "?";
            // Line 1: when, who, what kind. Line 2: the changes in plain words — the same wording
            // the phone page shows (ConfigHistory.describe folds the weather keys, booleans read
            // as On/Off), so every surface tells the same story.
            String line1 = when + " · " + getString(sourceLabel(it.optString("source")))
                    + " · " + getString(actionLabel(it.optString("action")));
            String summary = ConfigHistory.describe(it.optJSONArray("changes"), keyLabels(),
                    getString(R.string.toggle_on), getString(R.string.toggle_off), getString(R.string.set_none), 2);
            labels[i] = summary.isEmpty() ? line1 : line1 + "\n" + summary;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.maint_history)
                .setItems(labels, (d, w) -> confirmRestore(items.get(w)))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Technical key -> display name, from the config_key_labels arrays ("key|label"). */
    private java.util.Map<String, String> keyLabels() {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        for (String pair : getResources().getStringArray(R.array.config_key_labels)) {
            int bar = pair.indexOf('|');
            if (bar > 0) out.put(pair.substring(0, bar), pair.substring(bar + 1));
        }
        return out;
    }

    private static int sourceLabel(String s) {
        switch (s == null ? "" : s) {
            case "phone": return R.string.maint_source_phone;
            case "external": return R.string.maint_source_pc;
            default: return R.string.maint_source_tv;
        }
    }

    private static int actionLabel(String a) {
        switch (a == null ? "" : a) {
            case "clear": return R.string.maint_action_clear;
            case "restore": return R.string.maint_action_restore;
            default: return R.string.maint_action_write;
        }
    }

    private void confirmRestore(JSONObject item) {
        String backup = item.optString("backup");
        if (backup == null || backup.isEmpty()) {
            Toast.makeText(this, R.string.maint_no_backup, Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.maint_restore)
                .setMessage(R.string.maint_restore_confirm)
                .setPositiveButton(R.string.maint_restore, (d, w) -> {
                    if (overlay.history().restore(backup, "tv")) {
                        MainActivity.reapply();
                        Toast.makeText(this, R.string.maint_restored, Toast.LENGTH_SHORT).show();
                        build();
                        showCategory(0);
                        pick(0);
                    } else {
                        Toast.makeText(this, R.string.maint_restore_failed, Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private Item action(int title, int summary, Runnable body) {
        Item it = new Item(ACTION, getString(title), getString(summary), "");
        it.run = body;
        return it;
    }

    /**
     * The phone-facing maintenance service: a plain switch (operational state, not a theme value),
     * plus a row that shows the URL as a QR code for the phone's camera.
     */
    private Item maintenanceToggle() {
        Item it = new Item(TOGGLE, getString(R.string.maint_service),
                getString(R.string.maint_service_hint), String.valueOf(Maintenance.isEnabled(this)));
        refresh(it);
        it.onPick = answer -> {
            boolean next = Boolean.parseBoolean(answer[0]);
            Maintenance.setEnabled(this, next);
            it.raw = String.valueOf(next);
            if (next) QrDialog.show(this);   // the QR is the point of the switch
            return it.raw;
        };
        return it;
    }

    // ---------- what the rows do ----------

    private void openDockEditor() {
        Intent home = new Intent(this, MainActivity.class)
                .putExtra(EXTRA_OPEN_DOCK_EDITOR, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(home);
        finish();
    }

    /**
     * Restarts the home screen so the values just saved take effect. Killing this process kills the
     * launcher, which is what a restart means here: Android brings a home activity back immediately.
     */
    private void restartHome() {
        Intent home = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(home);
        Process.killProcess(Process.myPid());
    }

    private void reset() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.theme_reset)
                .setMessage(R.string.theme_reset_body)
                .setPositiveButton(R.string.theme_reset, (d, w) -> {
                    overlay.clear();
                    build();
                    showCategory(0);
                    pick(0);
                    hint.setText(R.string.theme_reset_done);
                    Toast.makeText(this, R.string.theme_reset_done, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void click(Item item, View row) {
        if (item.run != null) {
            item.run.run();
            return;
        }
        if (item.kind == TOGGLE) {
            item.onPick.save(new String[]{String.valueOf(!Boolean.parseBoolean(item.raw))});
            refresh(item);
            saved(item, row);
            return;
        }
        if (item.kind == PICK && item.choices != null) showPicker(item, row);
    }

    private void showPicker(Item item, View row) {
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(item.title);
        if (item.multi) {
            final boolean[] checked = item.picked.clone();
            b.setMultiChoiceItems(item.labels, checked, (d, which, on) -> checked[which] = on)
                    .setPositiveButton(android.R.string.ok, (d, w) -> {
                        item.picked = checked;
                        item.onPick.save(ticked(item));
                        refresh(item);
                        saved(item, row);
                    });
        } else {
            int at = indexOf(item.choices, item.raw);
            final int[] chosen = {at < 0 ? -1 : at};
            b.setSingleChoiceItems(item.labels, at, (d, which) -> chosen[0] = which)
                    .setPositiveButton(android.R.string.ok, (d, w) -> {
                        if (chosen[0] < 0) return;
                        String shown = item.onPick.save(new String[]{item.choices[chosen[0]]});
                        refresh(item);
                        if (shown != null && !shown.isEmpty()) item.display = shown;
                        saved(item, row);
                    });
        }
        b.setNegativeButton(android.R.string.cancel, null).show();
    }

    /**
     * Refreshes the row just acted on, in place. This used to be a whole-list rebind, which threw
     * focus away right after OK — with nothing highlighted the remote then felt dead.
     */
    private void saved(Item it, View row) {
        hint.setText(R.string.theme_changed_hint);
        if (row != null && row.isAttachedToWindow()) bindRow(row, it);
    }

    /** What the row shows for the value it holds now. */
    private void refresh(Item it) {
        if (it.multi) {
            it.display = it.onSaved != null ? it.onSaved.display() : hiddenCount(count(it.picked));
        } else if (it.kind == TOGGLE) {
            it.display = Boolean.parseBoolean(it.raw) ? getString(R.string.toggle_on) : getString(R.string.toggle_off);
        } else if (it.labels != null) {
            int i = indexOf(it.choices, it.raw);
            it.display = i < 0 ? it.raw : it.labels[i];
        } else if (it.suffix != null && !it.suffix.isEmpty()) {
            it.display = String.format(it.suffix, it.raw);
        } else {
            it.display = it.raw;
        }
    }

    private String[] ticked(Item item) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < item.picked.length; i++) if (item.picked[i]) out.add(item.choices[i]);
        return out.toArray(new String[0]);
    }

    private static int count(boolean[] checked) {
        int n = 0;
        for (boolean b : checked) if (b) n++;
        return n;
    }

    private String hiddenCount(int n) {
        return getResources().getQuantityString(R.plurals.set_hidden_count, n, n);
    }

    private static int indexOf(String[] values, String raw) {
        for (int i = 0; i < values.length; i++) if (values[i].equals(raw)) return i;
        return -1;
    }

    /** Every app the home screen may show, by name: the same source the tiles come from. */
    private List<App> installedApps() {
        PackageManager pm = getPackageManager();
        List<App> out = new ArrayList<>();
        for (ResolveInfo ri : TvApps.launchables(this, true)) {
            if (ri.activityInfo == null) continue;
            CharSequence label = ri.loadLabel(pm);
            out.add(new App(ri.activityInfo.packageName,
                    label == null ? ri.activityInfo.packageName : label.toString()));
        }
        out.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
        return out;
    }

    private void showCategory(int index) {
        current = index;
        Category c = cats.get(index);
        catTitle.setText(c.title);
        rowList.setAdapter(new RowAdapter(c.items));
    }

    /**
     * Makes `index` the category in use: rebuilds the rows only when it actually changed, so merely
     * walking the left column (or coming back to it from the right) never throws away scroll
     * position or bounces focus — the old full rebind did exactly that.
     */
    private void pick(int index) {
        if (index != current) showCategory(index);
        for (int i = 0; i < catList.getChildCount(); i++) {
            View child = catList.getChildAt(i);
            child.setSelected(catList.getChildAdapterPosition(child) == index);
        }
    }

    // ---------- adapters ----------

    private final class CatAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_settings_category, parent, false);
            return new RecyclerView.ViewHolder(v) { };
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            TextView v = (TextView) holder.itemView;
            v.setText(cats.get(position).title);
            v.setSelected(position == current);
            // On a TV the left column is a tab strip: landing on a category shows its rows at once,
            // so OK (or a click, for the rare pointer) is only a fallback for the same thing.
            v.setOnFocusChangeListener((x, hasFocus) -> {
                if (hasFocus) pick(position);
            });
            v.setOnClickListener(x -> {
                pick(position);
                if (!v.hasFocus()) v.requestFocus();
            });
        }

        @Override
        public int getItemCount() {
            return cats.size();
        }
    }

    private final class RowAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        private final List<Item> items;

        RowAdapter(List<Item> items) {
            this.items = items;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_settings_row, parent, false);
            return new RecyclerView.ViewHolder(v) { };
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            bindRow(holder.itemView, items.get(position));
        }

        @Override
        public int getItemCount() {
            return items.size();
        }
    }

    /** Writes one row's views; shared by the adapter and the in-place refresh after a change. */
    private void bindRow(View v, Item it) {
        ((TextView) v.findViewById(R.id.title)).setText(it.title);
        TextView summary = v.findViewById(R.id.summary);
        summary.setText(it.summary);
        summary.setVisibility(it.summary == null || it.summary.isEmpty() ? View.GONE : View.VISIBLE);
        ((TextView) v.findViewById(R.id.value)).setText(it.display);
        v.findViewById(R.id.dot).setVisibility(
                it.kind == TOGGLE && Boolean.parseBoolean(it.raw) ? View.VISIBLE : View.GONE);
        // INFO rows stay focusable so the remote never skips past them; OK shows the full value
        // (the theme-file path is longer than the row can print).
        boolean live = it.kind != INFO;
        v.setFocusable(true);
        v.setClickable(live);
        v.setOnClickListener(live ? x -> click(it, v)
                : x -> Toast.makeText(this, it.display, Toast.LENGTH_SHORT).show());
    }

    // ---------- tiny data holders ----------

    private interface Pick {
        /** Writes the answer (which may touch several keys); returns what the row should show, or null. */
        String save(String[] answer);
    }

    /** Calculates a row's displayed value from what it holds. */
    private interface Display {
        String display();
    }

    private static final class App {
        final String pkg;
        final String label;

        App(String pkg, String label) {
            this.pkg = pkg;
            this.label = label;
        }
    }

    private static final class Category {
        final String title;
        final List<Item> items;

        Category(String title, List<Item> items) {
            this.title = title;
            this.items = items;
        }
    }

    private static final class Item {
        final int kind;
        final String title;
        String summary;
        /** The value the way config.json has it. */
        String raw;
        /** The value the way the row shows it. */
        String display = "";
        String[] choices;
        String[] labels;
        /** Printed around `raw` (a percentage sign, say) when there are no labels to show. */
        String suffix;
        boolean multi;
        boolean[] picked;
        Pick onPick;
        Display onSaved;
        Runnable run;

        Item(int kind, String title, String summary, String raw) {
            this.kind = kind;
            this.title = title;
            this.summary = summary;
            this.raw = raw;
        }
    }
}
