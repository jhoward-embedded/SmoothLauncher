package com.smoothlauncher.app;

import android.content.ComponentName;
import android.content.Intent;
import android.graphics.drawable.Drawable;

/**
 * One launchable app. {@code icon} is filled lazily by the adapter's
 * background loader and cached in {@link IconCache}.
 */
final class AppInfo {
    final String label;
    final String packageName;
    final String activityName;
    /** Written on the icon pool, read on the UI thread — must be volatile. */
    volatile Drawable icon;

    AppInfo(String label, String packageName, String activityName) {
        this.label = label;
        this.packageName = packageName;
        this.activityName = activityName;
    }

    ComponentName component() {
        return new ComponentName(packageName, activityName);
    }

    Intent launchIntent() {
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        // TV-only apps declare LEANBACK_LAUNCHER instead of LAUNCHER; the
        // explicit component makes this category harmless on phones.
        intent.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        intent.setComponent(component());
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return intent;
    }

    /** Stable key for the icon cache and diffing. */
    String key() {
        return packageName + "/" + activityName;
    }
}
