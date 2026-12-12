# SmoothLauncher

A smooth, low-resource Android home launcher built for emulators.
The UI is a thin Java shell (views only); all sorting and search logic
lives in Rust and is called over JNI.

## Why it's fast

| Bottleneck in typical launchers | How SmoothLauncher avoids it |
|---|---|
| Sorting/filtering on the UI thread | Rust does it (`src/lib.rs`); Java gets one packed string |
| Per-item JNI calls during search | One `search()` call returns an `int[]` of indices |
| Full-size icon loads during scroll | Icons downscaled to 96px once, cached in an 8 MB LRU |
| `findViewById` in `getView` | ViewHolder pattern + view recycling |
| Icon work on the main thread | 2-thread background pool, stale-icon guard via view tags |
| Heavy layout hierarchies | Flat 2-level layout, no shadows/gradients per cell |
| Re-enumerating apps on every resume | Enumerate once; refresh only on package-change broadcasts |

Result: ~15 MB RAM typical, no jank on flings, instant search.

## Project layout

```
Cargo.toml                     Rust cdylib (libsmooth_launcher.so)
src/lib.rs                     Sorting, ranked search, packed index, JNI
app/src/main/java/com/smoothlauncher/app/
  MainActivity.java            Shell: enumeration, search debounce, lifecycle
  NativeCore.java              JNI bridge (buildIndex / search / count)
  AppAdapter.java              GridView adapter, recycling, async icons
  IconCache.java               8 MB LRU of downscaled icons
  AppInfo.java                 label/package/activity model
app/src/main/AndroidManifest.xml   HOME + LAUNCHER intent filters
build.ps1                      One-shot Rust + Gradle build
```

## Prerequisites

- Android SDK Platform 36 + build-tools (already in your SDK)
- JDK 17
- Rust with Android targets and `cargo-ndk`:

```powershell
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android i686-linux-android
cargo install cargo-ndk
```

## Build

```powershell
.\build.ps1            # release APK (debug-signed, installable)
.\build.ps1 -Debug     # debug APK
```

Or manually:

```powershell
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -t x86 -o app/jniLibs build --release --lib
.\gradlew.bat assembleRelease
```

Output: `app/build/outputs/apk/release/app-release.apk`

## Install on your emulator & make it the default home

```powershell
$adb = "C:\Users\Ward\AppData\Local\Android\Sdk\platform-tools\adb.exe"
& $adb install -r app\build\outputs\apk\release\app-release.apk
# Grant the HOME role so the system treats it as the home launcher:
& $adb shell cmd role add-role-holder android.app.role.HOME com.smoothlauncher.app 0
# Jump straight to it:
& $adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME
```

After that, pressing Home (or the emulator's Home button) opens
SmoothLauncher. To switch back, clear the default in
Settings → Apps → Default apps → Home app, or:

```powershell
& $adb shell cmd role remove-role-holder android.app.role.HOME com.smoothlauncher.app
```

## Android TV (flatscreen TV + streaming dongle)

The same APK runs on Android TV / Google TV dongles (Chromecast with
Google TV, Mi TV Stick, NVIDIA Shield, most Android TV boxes). At
runtime it detects Leanback (`FEATURE_LEANBACK` / TV uiMode) and
switches to a 10-foot UI — no separate build:

- Overscan-safe 48dp margins, fixed 5-column grid, 88dp icons
- Visible D-pad focus ring (the phone layout's selector is transparent)
- D-pad navigation: arrows move, OK/Enter launches, **up** from the top
  row focuses search, **down** from search returns to the grid,
  **Back** clears search, then relinquishes focus search → grid
- TV-only apps are enumerated too: both `LAUNCHER` and
  `LEANBACK_LAUNCHER` activities are listed (leanback entry preferred
  on TV), and TV entries launch via their leanback component
- 192px icons instead of 96px, sized for TV densities

### Install on the dongle

Dongle menus differ; on Chromecast with Google TV go to
Settings → Device Preferences → Developer options → enable
**Network debugging** (shows its IP), then from your PC:

```powershell
$adb = "C:\Users\Ward\AppData\Local\Android\Sdk\platform-tools\adb.exe"
& $adb connect <dongle-ip>:5555
& $adb install -r app\build\outputs\apk\release\app-release.apk
# Launch it once via remote-less adb:
& $adb shell am start -n com.smoothlauncher.app/.MainActivity
```

To make it the Home app, try the HOME role first
(Settings → Apps → Default apps → Home app on some builds):

```powershell
& $adb shell cmd role add-role-holder android.app.role.HOME com.smoothlauncher.app 0
& $adb shell am start -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER
```

After that the remote's Home button opens SmoothLauncher. Switch
back by clearing the default home app in Settings, or:

```powershell
& $adb shell cmd role remove-role-holder android.app.role.HOME com.smoothlauncher.app
```

**Fire TV Stick caveat:** Fire OS is a fork, not Android TV — it has
no Leanback home role and Amazon's UI intercepts the Home button.
SmoothLauncher still sideloads and runs there (launch it from
Settings → Applications → Manage installed apps, or via adb), and
its TV layout applies, but it can't fully replace the Fire TV home
screen without root. Any real Android TV / Google TV dongle works.

## Rust tests

```powershell
cargo test
```

Covers sorting, ranked search (prefix > word-prefix > substring >
package), malformed-line handling, and packed-index round-tripping.

## Notes

- **Emulator tip:** pair this with a `x86_64` system image and hardware
  acceleration (WHPX/HAXM) enabled — the launcher can't fix a
  software-rendered emulator, but it won't add jank on top of one.
- **Fallback:** if the native library fails to load, both app loading and
  search degrade to a pure-Java sorted/substring path so the launcher
  still works.
- Min SDK 24, target/compile SDK 36. No AndroidX dependencies — the APK
  is just the framework views + the Rust `.so`.
