package com.gathin.tvhome;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.util.Log;

import org.json.JSONObject;

/**
 * Lands the PackageInstaller status callbacks of the maintenance service's installs and
 * uninstalls (see MaintenanceApi): the system sends the "user must confirm" status first — the
 * receiver then opens the confirmation dialog on the TV — and the final result goes into
 * Maintenance's last result, where the phone page polls it.
 */
public class MaintenanceReceiver extends BroadcastReceiver {
    static final String ACTION = "com.gathin.tvhome.MAINT_RESULT";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        try {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.getApplicationContext().startActivity(confirm);
                }
                return;   // nothing to record yet: the dialog decides
            }
            JSONObject note = new JSONObject();
            note.put("kind", intent.getStringExtra("kind"));
            note.put("package", intent.getStringExtra("package"));
            note.put("state", status == PackageInstaller.STATUS_SUCCESS ? "success" : "failed");
            String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            note.put("message", message == null ? "" : message);
            note.put("at", System.currentTimeMillis());
            Maintenance.noteResult(ctx, note.toString());
        } catch (Exception e) {
            Log.w("TvHome.Maint", "result: " + e.getMessage());
        }
    }

    /** The PendingIntent the installer reports to; carries what the callback itself does not. */
    static PendingIntent sender(Context ctx, String kind, String pkg) {
        Intent intent = new Intent(ACTION)
                .setPackage(ctx.getPackageName())
                .putExtra("kind", kind)
                .putExtra("package", pkg == null ? "" : pkg);
        int code = (int) (System.currentTimeMillis() & 0xffff);
        // Must be MUTABLE: the installer fills the status extras (and the confirm-dialog intent)
        // into this PendingIntent at send time — an immutable one would silently drop them and
        // every install would report "failed" with no dialog. Before Android 12 PendingIntents
        // are mutable anyway, so the flag is simply ignored there.
        return PendingIntent.getBroadcast(ctx.getApplicationContext(), code, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
    }
}
