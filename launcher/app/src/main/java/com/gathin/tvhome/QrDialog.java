package com.gathin.tvhome;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * The pairing QR for the maintenance service, shown the moment the service is switched on —
 * from the theme settings screen or from the home screen's settings popup — and reachable again
 * from the Maintenance category. One white panel big enough for a phone camera across the room,
 * with the plain URL and token below for typing instead of scanning.
 */
final class QrDialog {
    private QrDialog() {
    }

    /** Shows the dialog; toasts a hint when the service is off or there is no address yet. */
    static void show(Activity activity) {
        String url = Maintenance.url(activity);
        if (url == null) {
            Toast.makeText(activity, R.string.maint_not_on, Toast.LENGTH_LONG).show();
            return;
        }
        Bitmap qr = qrBitmap(url, (int) (8 * activity.getResources().getDisplayMetrics().density));

        TextView urlView = new TextView(activity);
        urlView.setText(url);
        urlView.setTextIsSelectable(false);
        urlView.setGravity(Gravity.CENTER);
        urlView.setTypeface(Typeface.MONOSPACE);
        urlView.setTextSize(16);

        TextView tokenView = new TextView(activity);
        tokenView.setText(activity.getString(R.string.maint_token_label, Maintenance.token(activity)));
        tokenView.setGravity(Gravity.CENTER);
        tokenView.setTextSize(13);

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * activity.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad);
        box.setGravity(Gravity.CENTER);

        int quiet = 4 * 8;   // white frame around the code: the quiet zone the camera needs
        ImageView image = new ImageView(activity);
        image.setImageBitmap(qr);
        image.setBackground(new ColorDrawable(Color.WHITE));
        image.setPadding(quiet, quiet, quiet, quiet);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ip.bottomMargin = pad / 2;
        box.addView(image, ip);
        box.addView(urlView);
        box.addView(tokenView);

        new AlertDialog.Builder(activity)
                .setTitle(R.string.maint_qr_title)
                .setView(box)
                .setNegativeButton(R.string.maint_turn_off,
                        (d, w) -> Maintenance.setEnabled(activity, false))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private static Bitmap qrBitmap(String text, int modulePx) {
        QrCode code = QrCode.encode(text, QrCode.MEDIUM);
        boolean[][] modules = code.modules();
        int m = code.size();
        Bitmap bmp = Bitmap.createBitmap(m * modulePx, m * modulePx, Bitmap.Config.RGB_565);
        bmp.eraseColor(Color.WHITE);
        Canvas canvas = new Canvas(bmp);
        Paint paint = new Paint();
        paint.setColor(Color.BLACK);
        for (int y = 0; y < m; y++)
            for (int x = 0; x < m; x++)
                if (modules[y][x])
                    canvas.drawRect(x * modulePx, y * modulePx,
                            (x + 1) * modulePx, (y + 1) * modulePx, paint);
        return bmp;
    }
}
