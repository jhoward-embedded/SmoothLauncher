package com.smoothlauncher.app;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.LruCache;

/**
 * Bounded LRU cache of app icons, downscaled to a fixed size.
 *
 * This is the single biggest smoothness win for a launcher: PackageManager
 * icon loads are slow and full-size icons waste GPU texture memory. We
 * rasterize once at ~96px, cache the BitmapDrawable, and recycle views
 * against it. Cap is 8 MB — plenty for a few hundred apps at 96px.
 */
final class IconCache {
    private static final int MAX_KB = 8 * 1024;
    private static final int ICON_PX = 96;

    private final LruCache<String, Drawable> cache;

    IconCache() {
        cache = new LruCache<String, Drawable>(MAX_KB) {
            @Override
            protected int sizeOf(String key, Drawable value) {
                if (value instanceof BitmapDrawable) {
                    Bitmap bmp = ((BitmapDrawable) value).getBitmap();
                    if (bmp != null) {
                        return Math.max(1, bmp.getByteCount() / 1024);
                    }
                }
                return 1;
            }
        };
    }

    Drawable get(String key) {
        return cache.get(key);
    }

    void put(String key, Drawable drawable) {
        if (drawable != null) {
            cache.put(key, drawable);
        }
    }

    void evictAll() {
        cache.evictAll();
    }

    /**
     * Load + downscale an app icon. Call off the main thread.
     * Returns null if the app vanished between enumeration and load.
     */
    static Drawable loadDownscaled(Context context, AppInfo app) {
        return loadDownscaled(context, app, ICON_PX);
    }

    /** @param iconPx target size; TV cells need ~192px (88dp at TV density). */
    static Drawable loadDownscaled(Context context, AppInfo app, int iconPx) {
        int size = Math.max(1, iconPx);
        try {
            PackageManager pm = context.getPackageManager();
            Drawable raw = pm.getActivityIcon(app.component());
            if (raw == null) {
                raw = pm.getApplicationIcon(app.packageName);
            }
            if (raw == null) {
                return null;
            }
            if (raw instanceof BitmapDrawable) {
                Bitmap bmp = ((BitmapDrawable) raw).getBitmap();
                if (bmp != null && bmp.getWidth() <= size && bmp.getHeight() <= size) {
                    return raw;
                }
            }
            Bitmap scaled = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(scaled);
            raw.setBounds(0, 0, size, size);
            raw.draw(canvas);
            return new BitmapDrawable(context.getResources(), scaled);
        } catch (Exception e) {
            return null;
        }
    }
}
