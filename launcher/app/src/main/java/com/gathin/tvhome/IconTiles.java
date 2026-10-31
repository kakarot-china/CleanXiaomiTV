package com.gathin.tvhome;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.LruCache;

/**
 * A 16:9 tile built out of an app icon, for the apps that ship no TV banner (the TV's own settings,
 * gallery, screen cast, and any sideloaded phone app). Without it those tiles showed a 48dp icon on
 * the bare dark tile — about a third of it — and an icon as dark as the tile was nearly invisible.
 *
 * The picture is the icon centred on a fill taken from the icon's own colours, kept away from the
 * icon's brightness so a near-black or near-white icon still reads. Composed bitmaps are cached per
 * package: this TV has little memory and reload() would otherwise redraw every tile.
 */
final class IconTiles {
    /** Tile size in pixels: 16:9, and enough detail for the focus zoom on a 1080p TV. */
    private static final int W = 320, H = 180;

    private static LruCache<String, Bitmap> cache;

    private IconTiles() {
    }

    /**
     * The tile artwork for an app with no banner, or null when there is nothing to draw.
     * fillPercent: how much of the tile's height the icon takes.
     */
    static synchronized Drawable compose(Context ctx, String pkg, Drawable icon, int fillPercent) {
        if (icon == null || pkg == null) return null;
        if (cache == null) {
            cache = new LruCache<String, Bitmap>(4 * 1024 * 1024) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value.getByteCount();
                }
            };
        }
        // The key includes the fill: the same package can be composed again with a new
        // icon_tile_fill from the Settings screen, and the cache must not serve the old art.
        String key = pkg + "#" + fillPercent;
        Bitmap bmp = cache.get(key);
        if (bmp == null) {
            bmp = render(icon, fillPercent);
            if (bmp == null) return null;
            cache.put(key, bmp);
        }
        return new BitmapDrawable(ctx.getResources(), bmp);
    }

    /** The colour to put behind an icon shown on its own; the icon's hue, kept clear of its brightness. */
    static int fill(Drawable icon) {
        return icon == null ? 0xFF2C2C2E : fill(sample(icon));
    }

    private static Bitmap render(Drawable icon, int fillPercent) {
        Sample s = sample(icon);
        int base = fill(s);
        float[] hsv = new float[3];
        Color.colorToHSV(base, hsv);
        hsv[2] = Math.max(0f, hsv[2] - 0.14f);        // a soft top-left to bottom-right falloff
        int deep = Color.HSVToColor(hsv);
        Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, W, H, base, deep, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, H, p);

        int side = Math.round(H * (fillPercent > 0 ? fillPercent : 62) / 100f);
        int left = (W - side) / 2, top = (H - side) / 2;
        Drawable d = copy(icon);
        d.setBounds(left, top, left + side, top + side);
        d.draw(c);
        return bmp;
    }

    private static int fill(Sample s) {
        float[] hsv = new float[3];
        Color.colorToHSV(s.vivid, hsv);
        hsv[1] = Math.min(1f, hsv[1] * 0.8f + 0.06f);   // a hint of the app's colour, not a flat grey
        hsv[2] = 0.42f;
        int base = Color.HSVToColor(hsv);
        // Too close to the icon's own brightness and the icon disappears into it: push the fill away.
        if (Math.abs(luma(base) - s.luma) < 55f) {
            Color.colorToHSV(base, hsv);
            hsv[2] = s.luma > 128f ? 0.20f : 0.58f;
            base = Color.HSVToColor(hsv);
        }
        return base;
    }

    /** The icon's average colour, its most vivid colour, and how bright it is overall (0-255). */
    private static Sample sample(Drawable live) {
        Drawable d = copy(live);
        Rect saved = new Rect(d.getBounds());
        int n = 24;
        Bitmap bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        d.setBounds(0, 0, n, n);
        d.draw(c);
        d.setBounds(saved);
        long r = 0, g = 0, b = 0;
        int count = 0;
        float[] hsv = new float[3];
        int best = 0xFF444444;
        float bestScore = -1f;
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                int p = bmp.getPixel(x, y);
                if (Color.alpha(p) < 24) continue;      // the transparent corners of an adaptive icon
                r += Color.red(p);
                g += Color.green(p);
                b += Color.blue(p);
                count++;
                Color.colorToHSV(p, hsv);
                float score = hsv[1] * Math.min(1f, hsv[2] * 1.4f);
                if (score > bestScore) {
                    bestScore = score;
                    best = p;
                }
            }
        }
        bmp.recycle();
        if (count == 0) return new Sample(0xFF2C2C2E, 0xFF444444, 40f);
        int avg = Color.rgb((int) (r / count), (int) (g / count), (int) (b / count));
        return new Sample(avg, best, luma(avg));
    }

    private static Drawable copy(Drawable live) {
        return live.getConstantState() != null ? live.getConstantState().newDrawable().mutate() : live;
    }

    private static float luma(int colour) {
        return 0.2126f * Color.red(colour) + 0.7152f * Color.green(colour) + 0.0722f * Color.blue(colour);
    }

    private static final class Sample {
        final int avg;
        final int vivid;
        final float luma;

        Sample(int avg, int vivid, float luma) {
            this.avg = avg;
            this.vivid = vivid;
            this.luma = luma;
        }
    }
}
