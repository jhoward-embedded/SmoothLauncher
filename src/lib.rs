//! SmoothLauncher — Rust core.
//!
//! All hot-path logic lives here so the Java shell stays a thin view layer:
//!   * app sorting (case-insensitive, locale-free, allocation-light)
//!   * search filtering (prefix-ranked, substring fallback)
//!   * packed index encoding for a single JNI string transfer
//!
//! The Java side enumerates installed apps once, hands the raw
//! `label \t package \t activity` lines to Rust, and gets back a packed
//! index string. Every subsequent search is a single JNI call that returns
//! the matching indices — no per-item JNI chatter, no Java-side sorting.

use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{jstring, jintArray};
use std::sync::Mutex;
use std::sync::OnceLock;

/// One launchable app as reported by PackageManager.
#[derive(Clone, Debug)]
pub struct AppEntry {
    pub label: String,
    pub package: String,
    pub activity: String,
    /// Lower-cased label, cached so search never re-lowercases.
    pub label_lower: String,
}

/// Global app index. `OnceLock<Mutex<..>>` keeps this dependency-free and
/// avoids a lazy_static pull-in.
fn index() -> &'static Mutex<Vec<AppEntry>> {
    static INDEX: OnceLock<Mutex<Vec<AppEntry>>> = OnceLock::new();
    INDEX.get_or_init(|| Mutex::new(Vec::new()))
}

/// Sort comparator: case-insensitive label, then package as tie-breaker.
/// Uses plain byte-wise comparison on the pre-lowercased label — fast and
/// allocation-free, and perfectly adequate for Latin app labels. Non-Latin
/// labels still sort deterministically (by UTF-8 bytes).
fn sort_entries(entries: &mut [AppEntry]) {
    entries.sort_unstable_by(|a, b| {
        a.label_lower
            .cmp(&b.label_lower)
            .then_with(|| a.package.cmp(&b.package))
            .then_with(|| a.activity.cmp(&b.activity))
    });
}

/// Rank a single entry against a lower-cased query.
/// Lower is better: 0 = label prefix match, 1 = word prefix match,
/// 2 = substring anywhere, `None` = no match.
fn rank(entry: &AppEntry, query_lower: &str) -> Option<u8> {
    if query_lower.is_empty() {
        return Some(0);
    }
    let label = entry.label_lower.as_str();
    if label.starts_with(query_lower) {
        return Some(0);
    }
    // Word-prefix: "play store" matches "st" via the "store" word.
    for word in label.split(|c: char| c == ' ' || c == '-' || c == '_') {
        if word.starts_with(query_lower) {
            return Some(1);
        }
    }
    if label.contains(query_lower) {
        return Some(2);
    }
    // Fall back to package name so "com.google" style queries work too.
    if entry.package.contains(query_lower) {
        return Some(3);
    }
    None
}

/// Filter + rank the index for `query`. Returns indices into the sorted
/// index, best matches first. Empty query returns every index in order.
pub fn search_indices(entries: &[AppEntry], query: &str) -> Vec<i32> {
    let query_lower = query.to_lowercase();
    if query_lower.trim().is_empty() {
        return (0..entries.len() as i32).collect();
    }
    let mut scored: Vec<(u8, i32)> = Vec::with_capacity(entries.len());
    for (i, entry) in entries.iter().enumerate() {
        if let Some(r) = rank(entry, &query_lower) {
            scored.push((r, i as i32));
        }
    }
    // Stable sort by rank only — preserves alphabetical order within a rank
    // because the index itself is already sorted.
    scored.sort_by_key(|&(r, _)| r);
    scored.into_iter().map(|(_, i)| i).collect()
}

/// Parse the packed payload from Java: one app per line,
/// `label \t package \t activity`. Malformed lines are skipped.
pub fn parse_payload(payload: &str) -> Vec<AppEntry> {
    let mut entries: Vec<AppEntry> = Vec::new();
    for line in payload.lines() {
        let mut parts = line.splitn(3, '\t');
        let (Some(label), Some(package), Some(activity)) = (parts.next(), parts.next(), parts.next())
        else {
            continue;
        };
        if label.is_empty() || package.is_empty() || activity.is_empty() {
            continue;
        }
        entries.push(AppEntry {
            label: label.to_string(),
            package: package.to_string(),
            activity: activity.to_string(),
            label_lower: label.to_lowercase(),
        });
    }
    sort_entries(&mut entries);
    entries
}

/// Encode the sorted index as a single packed string for Java:
/// `label \t package \t activity` per line, in sorted order. Java splits
/// once and builds its model from this — one JNI transfer total.
pub fn encode_index(entries: &[AppEntry]) -> String {
    let mut out = String::with_capacity(entries.len() * 48);
    for (i, e) in entries.iter().enumerate() {
        if i > 0 {
            out.push('\n');
        }
        out.push_str(&e.label);
        out.push('\t');
        out.push_str(&e.package);
        out.push('\t');
        out.push_str(&e.activity);
    }
    out
}

// ---------------------------------------------------------------------------
// JNI entry points. Class: com.smoothlauncher.app.NativeCore
// ---------------------------------------------------------------------------

/// `static native String buildIndex(String payload)`
/// Stores the parsed+sorted index in Rust and returns the packed sorted
/// index string for the Java model.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_smoothlauncher_app_NativeCore_buildIndex<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    payload: JString<'local>,
) -> jstring {
    let Ok(java_str) = env.get_string(&payload) else {
        return std::ptr::null_mut();
    };
    let text = java_str.to_string_lossy();
    let entries = parse_payload(&text);
    let packed = encode_index(&entries);
    if let Ok(mut guard) = index().lock() {
        *guard = entries;
    }
    match env.new_string(&packed) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// `static native int[] search(String query)`
/// Returns matching indices (into the sorted index), best first.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_smoothlauncher_app_NativeCore_search<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    query: JString<'local>,
) -> jintArray {
    let Ok(java_str) = env.get_string(&query) else {
        return std::ptr::null_mut();
    };
    let text = java_str.to_string_lossy();
    let Ok(guard) = index().lock() else {
        return std::ptr::null_mut();
    };
    let results = search_indices(&guard, &text);
    match env.new_int_array(results.len() as i32) {
        Ok(array) => {
            if env.set_int_array_region(&array, 0, &results).is_err() {
                return std::ptr::null_mut();
            }
            array.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

/// `static native int count()`
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_smoothlauncher_app_NativeCore_count<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> i32 {
    match index().lock() {
        Ok(guard) => guard.len() as i32,
        Err(_) => 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample() -> Vec<AppEntry> {
        parse_payload(
            "Play Store\tcom.android.vending\t.VendingActivity\n\
             gmail\tcom.google.android.gm\t.GmailActivity\n\
             Camera\tcom.android.camera2\t.CameraActivity\n\
             Chrome\tcom.android.chrome\t.ChromeActivity",
        )
    }

    #[test]
    fn sorts_case_insensitively() {
        let entries = sample();
        let labels: Vec<&str> = entries.iter().map(|e| e.label.as_str()).collect();
        assert_eq!(labels, vec!["Camera", "Chrome", "gmail", "Play Store"]);
    }

    #[test]
    fn empty_query_returns_all_in_order() {
        let entries = sample();
        assert_eq!(search_indices(&entries, ""), vec![0, 1, 2, 3]);
        assert_eq!(search_indices(&entries, "   "), vec![0, 1, 2, 3]);
    }

    #[test]
    fn prefix_beats_substring() {
        let entries = sample();
        // "ch" -> Chrome (prefix, rank 0) only.
        assert_eq!(search_indices(&entries, "ch"), vec![1]);
        // "a" -> Camera (substring), gmail (substring) — alphabetical order kept.
        let hits = search_indices(&entries, "a");
        assert!(hits.contains(&0)); // Camera
        assert!(hits.contains(&2)); // gmail
    }

    #[test]
    fn word_prefix_matches() {
        let entries = sample();
        // "st" matches "Play Store" via the "store" word.
        assert_eq!(search_indices(&entries, "st"), vec![3]);
    }

    #[test]
    fn package_fallback_matches() {
        let entries = sample();
        assert_eq!(search_indices(&entries, "vending"), vec![3]);
    }

    #[test]
    fn skips_malformed_lines() {
        let entries = parse_payload("Good\tcom.good\t.A\nBadLine\n\tcom.empty\t.B\nAlso\t\t.C");
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].package, "com.good");
    }

    #[test]
    fn encode_round_trips() {
        let entries = sample();
        let packed = encode_index(&entries);
        let again = parse_payload(&packed);
        assert_eq!(again.len(), entries.len());
        assert_eq!(again[0].label, "Camera");
    }
}
