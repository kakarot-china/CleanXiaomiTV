package com.gathin.tvhome;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Every installed app a home screen may show: the TV apps (a LEANBACK_LAUNCHER entry), plus, when the
 * owner asked for them, the phone-style ones that only answer a plain LAUNCHER probe — the TV's own
 * settings, gallery, screen cast and any sideloaded phone app.
 *
 * Never returned, in either mode:
 *  - this launcher itself,
 *  - any other home-screen app (the HOME category): disabling or launching those is the black-screen
 *    trap the README warns about,
 *  - SystemUI and its easter eggs,
 *  - LeakCanary debug activities (an app whose only plain entry is its leak report is not launchable).
 */
final class TvApps {
    private TvApps() {
    }

    /** One ResolveInfo per launchable package; TV apps first, then the phone-style ones. */
    static List<ResolveInfo> launchables(Context ctx, boolean includePhoneApps) {
        PackageManager pm = ctx.getPackageManager();
        Set<String> homes = new HashSet<>();
        for (ResolveInfo ri : pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)) {
            if (ri.activityInfo != null) homes.add(ri.activityInfo.packageName);
        }
        List<ResolveInfo> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        collect(out, seen, pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0), homes, ctx);
        if (includePhoneApps) collect(out, seen, pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0), homes, ctx);
        return out;
    }

    /** Adds the first activity of every new launchable package, in the order the probe returned them. */
    private static void collect(List<ResolveInfo> out, Set<String> seen, List<ResolveInfo> found,
                                Set<String> homes, Context ctx) {
        for (ResolveInfo ri : found) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(ctx.getPackageName()) || homes.contains(pkg)
                    || pkg.equals("com.android.systemui") || pkg.endsWith(".systemui")
                    || ri.activityInfo.name.contains("leakcanary")) continue;
            if (seen.add(pkg)) out.add(ri);
        }
    }
}
