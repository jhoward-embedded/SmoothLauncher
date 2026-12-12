package com.smoothlauncher.app;

/**
 * JNI bridge to the Rust core (libsmooth_launcher.so).
 * All sorting/searching happens in Rust; Java only enumerates apps and
 * renders views.
 */
public final class NativeCore {
    /** False if the .so failed to load; callers must use the Java fallback. */
    public static final boolean AVAILABLE;

    static {
        boolean loaded;
        try {
            System.loadLibrary("smooth_launcher");
            loaded = true;
        } catch (Throwable t) {
            loaded = false;
        }
        AVAILABLE = loaded;
    }

    private NativeCore() {
    }

    /**
     * Hand the raw {@code label\tpackage\tactivity} lines to Rust.
     * Rust parses, sorts, stores the index, and returns the packed sorted
     * index in the same format.
     */
    public static native String buildIndex(String payload);

    /**
     * Search the Rust index. Returns indices into the sorted index,
     * best matches first. Empty query returns all indices in order.
     */
    public static native int[] search(String query);

    /** Number of apps in the Rust index. */
    public static native int count();
}
