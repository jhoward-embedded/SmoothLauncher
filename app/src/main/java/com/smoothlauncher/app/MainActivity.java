package com.smoothlauncher.app;

import android.app.Activity;
import android.app.UiModeManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * SmoothLauncher home screen.
 *
 * Performance design (the whole point of this app):
 *  - App enumeration + icon rasterization happen on a background thread;
 *    the first frame is just the search bar + spinner.
 *  - Sorting/searching happen in Rust (NativeCore). Java receives one
 *    packed string, splits it once, and never re-sorts.
 *  - Search is debounced (120 ms) and runs the Rust filter off the UI
 *    thread; results swap into the adapter as an index array.
 *  - GridView with view recycling + an 8 MB LRU icon cache (see AppAdapter
 *    and IconCache) keeps flings at 60 fps even on a weak emulator.
 *  - Package add/remove broadcasts refresh the index in the background.
 */
public final class MainActivity extends Activity {
    private static final String TAG = "SmoothLauncher";
    private static final long SEARCH_DEBOUNCE_MS = 120;
    private static final long PACKAGE_RELOAD_DEBOUNCE_MS = 300;
    /** TV cells are 88dp; at TV densities that needs ~192px source icons. */
    private static final int TV_ICON_PX = 192;

    /** True on Android TV / Google TV dongles; selects the TV layout + D-pad paths. */
    private boolean isTv;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService background = Executors.newSingleThreadExecutor();

    private AppAdapter adapter;
    private GridView grid;
    private EditText searchBox;
    private TextView emptyText;
    private ProgressBar spinner;

    private BroadcastReceiver packageReceiver;
    /** Monotonic token: only the latest queued search may update the adapter. */
    private final AtomicInteger searchSeq = new AtomicInteger();
    private final Runnable searchRunnable = new Runnable() {
        @Override
        public void run() {
            runSearch();
        }
    };
    private final Runnable reloadRunnable = new Runnable() {
        @Override
        public void run() {
            loadApps();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        isTv = detectTelevision();
        setContentView(isTv ? R.layout.activity_main_tv : R.layout.activity_main);

        grid = findViewById(R.id.app_grid);
        searchBox = findViewById(R.id.search_box);
        emptyText = findViewById(R.id.empty_text);
        spinner = findViewById(R.id.loading_spinner);

        adapter = new AppAdapter(this,
                isTv ? R.layout.item_app_tv : R.layout.item_app,
                isTv ? TV_ICON_PX : 96);
        if (isTv) {
            // Remote-first: land focus on the grid; D-pad up reaches search.
            grid.post(new Runnable() {
                @Override
                public void run() {
                    if (getCurrentFocus() == null) {
                        grid.requestFocus();
                    }
                }
            });
        }
        grid.setAdapter(adapter);
        grid.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                launch(position);
            }
        });

        searchBox.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                mainHandler.removeCallbacks(searchRunnable);
                mainHandler.postDelayed(searchRunnable, SEARCH_DEBOUNCE_MS);
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });

        searchBox.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                        && event.getAction() == KeyEvent.ACTION_DOWN)) {
                mainHandler.removeCallbacks(searchRunnable);
                hideKeyboard();
                runSearch();
                return true;
            }
            return false;
        });

        registerPackageReceiver();
        loadApps();
    }

    private boolean detectTelevision() {
        PackageManager pm = getPackageManager();
        if (pm != null && pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) {
            return true;
        }
        UiModeManager uimm = (UiModeManager) getSystemService(UI_MODE_SERVICE);
        return uimm != null
                && uimm.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION;
    }

    /**
     * TV focus hand-off between the grid and the search box. GridView owns
     * left/right/up/down selection inside the grid, but it has no notion of
     * leaving the grid upward into the search box, so D-pad up from the top
     * row focuses search (bringing up the on-screen keyboard), and D-pad
     * down from search returns to the grid.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (isTv && event.getAction() == KeyEvent.ACTION_DOWN) {
            View focus = getCurrentFocus();
            if (focus == grid && event.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP) {
                int cols = grid.getNumColumns();
                // numColumns is 5 in the TV layout; fall back to 1 defensively.
                if (grid.getSelectedItemPosition() < Math.max(1, cols)) {
                    searchBox.requestFocus();
                    searchBox.setSelection(searchBox.getText().length());
                    return true;
                }
            } else if (focus == searchBox && event.getKeyCode() == KeyEvent.KEYCODE_DPAD_DOWN
                    && !isKeyboardShown()) {
                // When the on-screen keyboard is up, D-pad down belongs to
                // the IME (moving between key rows); only leave search for
                // the grid once the keyboard is hidden.
                grid.requestFocus();
                if (grid.getSelectedItemPosition() < 0) {
                    grid.setSelection(0);
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /** Heuristic (pre-API-30 compatible): visible frame shrinks when the IME is up. */
    private boolean isKeyboardShown() {
        android.graphics.Rect rect = new android.graphics.Rect();
        getWindow().getDecorView().getWindowVisibleDisplayFrame(rect);
        int screenHeight = getResources().getDisplayMetrics().heightPixels;
        return screenHeight > 0 && (screenHeight - rect.bottom) > screenHeight / 6;
    }

    /** Pressing Home on the running (singleTask) launcher resets the screen. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        resetHomeState();
    }

    @Override
    @SuppressWarnings("deprecation") // Back-to-clear-search; super for normal back.
    public void onBackPressed() {
        if (searchBox != null && searchBox.getText().length() > 0) {
            resetHomeState();
        } else if (isTv && getCurrentFocus() == searchBox) {
            grid.requestFocus(); // Back out of search onto the grid first.
        } else if (isTv) {
            // Home screen on TV: nowhere to go back to; swallow instead of
            // finishing the launcher activity.
        } else {
            super.onBackPressed();
        }
    }

    private void resetHomeState() {
        if (searchBox == null) {
            return;
        }
        mainHandler.removeCallbacks(searchRunnable);
        searchBox.setText("");
        mainHandler.removeCallbacks(searchRunnable); // setText re-posts via the watcher
        if (isTv) {
            if (grid != null) {
                grid.requestFocus();
            }
        } else {
            searchBox.clearFocus();
        }
        hideKeyboard();
        if (grid != null) {
            grid.setSelectionFromTop(0, 0);
        }
        runSearch();
    }

    private void hideKeyboard() {
        InputMethodManager imm =
                (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null && searchBox != null) {
            imm.hideSoftInputFromWindow(searchBox.getWindowToken(), 0);
        }
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(searchRunnable);
        mainHandler.removeCallbacks(reloadRunnable);
        searchSeq.incrementAndGet(); // Invalidate any search result still in flight.
        if (packageReceiver != null) {
            try {
                unregisterReceiver(packageReceiver);
            } catch (IllegalArgumentException ignored) {
                // Already unregistered.
            }
            packageReceiver = null;
        }
        if (adapter != null) {
            adapter.shutdown();
        }
        background.shutdownNow();
        super.onDestroy();
    }

    // -- App loading ---------------------------------------------------------

    private void loadApps() {
        spinner.setVisibility(View.VISIBLE);
        background.execute(new Runnable() {
            @Override
            public void run() {
                final List<AppInfo> apps = enumerateApps();
                final String payload = buildPayload(apps);
                String packed = null;
                if (NativeCore.AVAILABLE) {
                    try {
                        packed = NativeCore.buildIndex(payload);
                    } catch (Throwable t) {
                        packed = null; // Fall through to the sorted Java fallback.
                    }
                }
                final List<AppInfo> sorted = parsePacked(packed, apps);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        spinner.setVisibility(View.GONE);
                        adapter.setAll(sorted);
                        updateEmptyState();
                        if (isTv && getCurrentFocus() == null) {
                            grid.requestFocus();
                        }
                        // Re-apply any query typed while loading.
                        runSearch();
                    }
                });
            }
        });
    }

    /** Enumerate launchable apps. Background thread only — this is slow. */
    private List<AppInfo> enumerateApps() {
        PackageManager pm = getPackageManager();
        // TV apps (Netflix, YouTube TV, ...) declare LEANBACK_LAUNCHER, often
        // without LAUNCHER; phone-only apps do the reverse. Query both and
        // dedupe by component so either kind of device shows everything.
        List<ResolveInfo> resolved = new ArrayList<>();
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        Intent leanbackIntent = new Intent(Intent.ACTION_MAIN);
        leanbackIntent.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        // Query order decides which component wins the dedupe for apps that
        // declare both: the leanback entry on TV, the phone entry elsewhere.
        Intent[] queries = isTv
                ? new Intent[]{leanbackIntent, intent}
                : new Intent[]{intent, leanbackIntent};
        for (Intent query : queries) {
            resolved.addAll(pm.queryIntentActivities(query, 0));
        }

        List<AppInfo> apps = new ArrayList<>(resolved.size());
        Set<String> seen = new HashSet<>();
        for (ResolveInfo info : resolved) {
            if (info.activityInfo == null) {
                continue;
            }
            String pkg = info.activityInfo.packageName;
            String cls = info.activityInfo.name;
            if (pkg == null || cls == null || !seen.add(pkg + "/" + cls)) {
                continue;
            }
            // Skip ourselves so the drawer doesn't list the launcher.
            if (getPackageName().equals(pkg)) {
                continue;
            }
            CharSequence label = info.loadLabel(pm);
            String labelStr = label != null ? label.toString() : pkg;
            apps.add(new AppInfo(labelStr, pkg, cls));
        }
        return apps;
    }

    private static String buildPayload(List<AppInfo> apps) {
        StringBuilder sb = new StringBuilder(apps.size() * 48);
        for (int i = 0; i < apps.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            AppInfo app = apps.get(i);
            sb.append(sanitize(app.label)).append('\t')
                    .append(sanitize(app.packageName)).append('\t')
                    .append(sanitize(app.activityName));
        }
        return sb.toString();
    }

    /** Tabs/newlines would corrupt the packed format; flatten them. */
    private static String sanitize(String value) {
        if (value == null) {
            return "";
        }
        return value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    /**
     * Parse Rust's sorted packed index back into AppInfo objects.
     * Falls back to the unsorted enumeration if Rust returned nothing
     * (e.g. native lib failed to load).
     */
    private static List<AppInfo> parsePacked(String packed, List<AppInfo> fallback) {
        if (packed == null || packed.isEmpty()) {
            return sortedCopy(fallback);
        }
        String[] lines = packed.split("\n", -1);
        List<AppInfo> out = new ArrayList<>(lines.length);
        for (String line : lines) {
            String[] parts = line.split("\t", -1);
            if (parts.length != 3) {
                continue;
            }
            out.add(new AppInfo(parts[0], parts[1], parts[2]));
        }
        return out.isEmpty() ? sortedCopy(fallback) : out;
    }

    /** Java-side sort for the no-Rust path, matching Rust's ordering. */
    private static List<AppInfo> sortedCopy(List<AppInfo> in) {
        List<AppInfo> copy = new ArrayList<>(in);
        Collections.sort(copy, (a, b) -> {
            int c = a.label.compareToIgnoreCase(b.label);
            return c != 0 ? c : a.packageName.compareTo(b.packageName);
        });
        return copy;
    }

    // -- Search --------------------------------------------------------------

    private void runSearch() {
        final String query = searchBox.getText().toString();
        final int seq = searchSeq.incrementAndGet();
        background.execute(new Runnable() {
            @Override
            public void run() {
                int[] indices = null;
                if (NativeCore.AVAILABLE) {
                    try {
                        indices = NativeCore.search(query);
                    } catch (Throwable t) {
                        indices = null;
                    }
                }
                // Null (lib missing or JNI failure) means "no answer", not "no matches".
                final int[] result = indices != null ? indices : fallbackIndices(query);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (seq != searchSeq.get()) {
                            return; // Superseded by a newer keystroke/reload.
                        }
                        adapter.setVisibleIndices(result);
                        updateEmptyState();
                    }
                });
            }
        });
    }

    /** Pure-Java fallback if the native lib is missing. Runs off the UI thread. */
    private int[] fallbackIndices(String query) {
        String q = query.trim().toLowerCase(Locale.ROOT);
        List<AppInfo> all = adapter.all();
        int[] hits = new int[all.size()];
        int n = 0;
        for (int i = 0; i < all.size(); i++) {
            AppInfo app = all.get(i);
            if (q.isEmpty()
                    || app.label.toLowerCase(Locale.ROOT).contains(q)
                    || app.packageName.toLowerCase(Locale.ROOT).contains(q)) {
                hits[n++] = i;
            }
        }
        return Arrays.copyOf(hits, n);
    }

    private void updateEmptyState() {
        boolean empty = adapter.getCount() == 0;
        emptyText.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (empty) {
            emptyText.setText(searchBox.getText().length() == 0
                    ? getString(R.string.no_apps)
                    : getString(R.string.no_apps));
        }
    }

    // -- Launching -----------------------------------------------------------

    private void launch(int position) {
        AppInfo app = adapter.visibleAt(position);
        if (app == null) {
            Log.w(TAG, "launch: no app at position " + position);
            return;
        }
        Log.d(TAG, "launch: " + app.label + " -> " + app.component());
        // Prefer PackageManager's canonical launch intent (handles
        // activity-aliases correctly); fall back to the explicit component
        // we enumerated at load time.
        Intent intent;
        if (isTv) {
            // Prefer the enumerated (leanback) component: for TV-only apps
            // getLaunchIntentForPackage() returns null, and for dual apps it
            // returns the phone activity, which is the wrong entry point.
            intent = app.launchIntent();
        } else {
            intent = getPackageManager().getLaunchIntentForPackage(app.packageName);
            if (intent == null) {
                intent = app.launchIntent();
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(intent);
        } catch (Exception e) {
            Log.e(TAG, "failed to launch " + app.component(), e);
            Toast.makeText(this, "Couldn't open " + app.label, Toast.LENGTH_SHORT).show();
        }
    }

    // -- Package changes -----------------------------------------------------

    private void registerPackageReceiver() {
        packageReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                // Debounce bursts (installing several apps at once). The named
                // runnable is what removeCallbacks must target — the previous
                // anonymous runnable could never be cancelled, so every
                // broadcast queued its own full reload.
                mainHandler.removeCallbacks(reloadRunnable);
                mainHandler.postDelayed(reloadRunnable, PACKAGE_RELOAD_DEBOUNCE_MS);
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addDataScheme("package");
        registerReceiver(packageReceiver, filter);
    }
}
