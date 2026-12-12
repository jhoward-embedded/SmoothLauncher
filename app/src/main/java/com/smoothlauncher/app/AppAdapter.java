package com.smoothlauncher.app;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Grid adapter with view recycling + async icon loading.
 *
 * Smoothness rules enforced here:
 *  - ViewHolder pattern: no findViewById during scroll.
 *  - Icons load on a small background pool, never on the UI thread.
 *  - A per-view tag token guards against recycled views showing stale icons.
 *  - {@link #setVisibleIndices} swaps the visible subset in O(1) — the full
 *    list is never copied or re-sorted on the Java side.
 */
final class AppAdapter extends BaseAdapter {
    private final Context context;
    private final LayoutInflater inflater;
    private final IconCache iconCache;
    private final ExecutorService iconPool;
    private final int itemLayoutRes;
    private final int iconPx;

    /** Full sorted index, mirrors the Rust index order. */
    private List<AppInfo> all = new ArrayList<>();
    /** Indices into {@link #all} currently visible (from Rust search). */
    private int[] visible = new int[0];
    /** Icon loads in flight, key -> cells waiting on it; prevents duplicate decodes. Guarded by itself. */
    private final Map<String, List<ViewHolder>> pendingIcons = new HashMap<>();

    private final Runnable notifyRunnable = new Runnable() {
        @Override
        public void run() {
            notifyDataSetChanged();
        }
    };

    AppAdapter(Context context) {
        this(context, R.layout.item_app, 96);
    }

    AppAdapter(Context context, int itemLayoutRes, int iconPx) {
        this.context = context;
        this.inflater = LayoutInflater.from(context);
        this.iconCache = new IconCache();
        this.itemLayoutRes = itemLayoutRes;
        this.iconPx = iconPx;
        // 2 threads: enough to keep up with flings, cheap enough to leave
        // cores free for the emulator's renderer.
        this.iconPool = Executors.newFixedThreadPool(2);
    }

    void setAll(List<AppInfo> all) {
        // Keys survive an app update (same package/activity, new icon), so a
        // reload must drop cached icons or updated apps keep their old one.
        iconCache.evictAll();
        this.all = all;
        this.visible = new int[all.size()];
        for (int i = 0; i < all.size(); i++) {
            visible[i] = i;
        }
        notifyDataSetChanged();
    }

    /** Called from Rust search results. Runs on the UI thread. */
    void setVisibleIndices(int[] indices) {
        this.visible = indices != null ? indices : new int[0];
        notifyDataSetChanged();
    }

    List<AppInfo> all() {
        return all;
    }

    AppInfo visibleAt(int position) {
        if (position < 0 || position >= visible.length) {
            return null;
        }
        int idx = visible[position];
        return (idx >= 0 && idx < all.size()) ? all.get(idx) : null;
    }

    @Override
    public int getCount() {
        return visible.length;
    }

    @Override
    public Object getItem(int position) {
        return visibleAt(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        ViewHolder holder;
        View view;
        if (convertView == null) {
            view = inflater.inflate(itemLayoutRes, parent, false);
            holder = new ViewHolder();
            holder.icon = view.findViewById(R.id.app_icon);
            holder.label = view.findViewById(R.id.app_label);
            view.setTag(holder);
        } else {
            view = convertView;
            holder = (ViewHolder) view.getTag();
        }

        AppInfo app = visibleAt(position);
        if (app == null) {
            holder.icon.setImageDrawable(null);
            holder.label.setText("");
            holder.boundKey = null;
            return view;
        }

        holder.label.setText(app.label);
        holder.boundKey = app.key();

        Drawable cached = app.icon != null ? app.icon : iconCache.get(app.key());
        if (cached != null) {
            holder.icon.setImageDrawable(cached);
            return view;
        }

        // Placeholder while loading; holder.boundKey guards against a
        // late-arriving icon landing on a recycled cell.
        holder.icon.setImageDrawable(null);
        final String key = app.key();
        synchronized (pendingIcons) {
            List<ViewHolder> waiters = pendingIcons.get(key);
            if (waiters != null) {
                waiters.add(holder); // Load already queued; just wait on it.
                return view;
            }
            waiters = new ArrayList<>();
            waiters.add(holder);
            pendingIcons.put(key, waiters);
        }
        iconPool.execute(new Runnable() {
            @Override
            public void run() {
                Drawable loaded;
                try {
                    loaded = IconCache.loadDownscaled(context, app, iconPx);
                } catch (Throwable t) {
                    loaded = null;
                }
                final List<ViewHolder> waiters;
                synchronized (pendingIcons) {
                    waiters = pendingIcons.remove(key);
                }
                if (loaded != null) {
                    app.icon = loaded;
                    iconCache.put(key, loaded);
                }
                if (waiters == null) {
                    return;
                }
                final Drawable result = loaded;
                for (final ViewHolder waiter : waiters) {
                    waiter.icon.post(new Runnable() {
                        @Override
                        public void run() {
                            // Only apply if this cell still shows the same app.
                            if (result != null && key.equals(waiter.boundKey)) {
                                waiter.icon.setImageDrawable(result);
                            }
                        }
                    });
                }
            }
        });
        return view;
    }

    void shutdown() {
        synchronized (pendingIcons) {
            pendingIcons.clear();
        }
        iconPool.shutdownNow();
        iconCache.evictAll();
    }

    private static final class ViewHolder {
        ImageView icon;
        TextView label;
        /** Key of the app this cell currently shows; stale-icon guard. */
        String boundKey;
    }
}
