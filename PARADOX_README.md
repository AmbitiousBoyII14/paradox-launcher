# Paradox Launcher

**Paradox Launcher** is a fork of [Lawnchair](https://github.com/LawnchairLauncher/lawnchair) (`16-dev` branch) that adds an integrated **RootCore** module while preserving all upstream Lawnchair features and Android 15 compatibility.

---

## What's new in Paradox

### RootCore (optional root integration)
- **Root detection** via libsu 6.x (already in upstream deps)
- **Permission handling** — graceful degradation when root is unavailable
- **Root command execution** — interactive terminal inside the launcher
- **Root file manager** — browse, read, write, copy, delete with root privileges
- **Device tools** — remount, reboot modes, package operations, prop writes
- **Operation history** — ring buffer of the last 200 root commands
- Root features are **completely optional**; the launcher is fully functional on non-rooted devices

### UI / Theme
- Material You 3 / Pixel Launcher aesthetic refinements via `ParadoxTheme`
- Extended color tokens and typography scale in `ParadoxThemeProvider`
- RootCore panel reachable via **Settings → Paradox → RootCore**

---

## Architecture

```
lawnchair/src/app/lawnchair/
└── paradox/
    ├── ParadoxLauncherApp.kt          ← Application subclass, wires RootCore
    ├── root/
    │   └── RootCore.kt                ← libsu wrapper, state machine, history
    ├── theme/
    │   └── ParadoxTheme.kt            ← Extended Material You tokens
    └── ui/
        ├── preferences/
        │   └── ParadoxPreferencesDestination.kt  ← Settings entry-point
        └── root/
            └── RootCoreScreen.kt      ← Full-screen RootCore Compose UI
```

All new files are **additive** — no upstream files are deleted or rewritten.
Upstream Lawnchair code is modified only where strictly necessary (manifest `android:name`, preferences navigation).

---

## Build

Requirements identical to upstream Lawnchair 16-dev:
- Android Studio Meerkat or newer
- JDK 21
- AGP 9.5.x, Kotlin 2.4.x

```bash
# Clone the fork
git clone https://github.com/AmbitiousBoyII14/paradox-launcher.git
cd paradox-launcher
git checkout paradox-dev

# Build debug APK
./gradlew :lawnchair:assembleDebug
```

The `paradox-dev` branch is based on `16-dev` tip (`8b223007dd4c`).

---

## Changes from upstream

| File | Type | Description |
|---|---|---|
| `lawnchair/src/app/lawnchair/paradox/ParadoxLauncherApp.kt` | New | Application subclass |
| `lawnchair/src/app/lawnchair/paradox/root/RootCore.kt` | New | Root integration via libsu |
| `lawnchair/src/app/lawnchair/paradox/theme/ParadoxTheme.kt` | New | Extended Material You tokens |
| `lawnchair/src/app/lawnchair/paradox/ui/preferences/ParadoxPreferencesDestination.kt` | New | Settings card |
| `lawnchair/src/app/lawnchair/paradox/ui/root/RootCoreScreen.kt` | New | Root panel Compose UI |
| `lawnchair/AndroidManifest.xml` | Modified | `android:name` → `ParadoxLauncherApp` |
| `lawnchair/src/app/lawnchair/ui/preferences/destinations/PreferencesDashboard.kt` | Modified | Inject `ParadoxPreferencesSection` |

---

## libsu dependency

libsu is already declared in upstream `gradle/libs.versions.toml`:

```toml
[versions]
libsu = "6.0.0"

[libraries]
libsu-core    = { group = "com.github.topjohnwu.libsu", name = "core",    version.ref = "libsu" }
libsu-service = { group = "com.github.topjohnwu.libsu", name = "service", version.ref = "libsu" }
```

No new dependencies are required.

---

## License

Apache 2.0 — same as upstream Lawnchair.
