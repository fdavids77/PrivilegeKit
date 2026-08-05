# PrivilegeKit

> Application-level Xposed injection for locked Android devices — no bootloader unlock, no root, no APK modification.

[![License](https://img.shields.io/badge/license-GPL--3.0-blue.svg)](LICENSE)
[![Android](https://img.shields.io/badge/android-10%2B-green.svg)](https://android.com)
[![Status](https://img.shields.io/badge/status-research%2Factive-orange.svg)]()

---

## The Problem

Android vendors are systematically removing bootloader unlock capabilities:

- **Samsung** — removed entirely in One UI 8 (mid-2025)
- **Xiaomi** — 180-day waits, one unlock per account per year  
- **OnePlus / Motorola** — tightening restrictions
- **Google Pixel** — last major OEM with full support, but adding more attestation layers

Traditional Xposed/root tooling (Magisk → LSPosed → modules) depends on bootloader unlock. As that path closes, **application-level injection becomes the only viable future** for Android customisation and security research.

Existing partial solutions each have critical gaps:

| Tool | Approach | Gap |
|---|---|---|
| LSPatch | Patch target APK | Server-side ban detection from signature change |
| ShizuPosed | `process_vm_writev` post-fork | Too late for class-load-time hooks |
| Shizuku + modules | UID 2000 shell | No Xposed bridge |
| CVE exploits | Transient kernel root | Session-only, no Zygisk |

PrivilegeKit fills the gap.

---

## The Approach

**Inject WaEnhancer (and other Xposed modules) into the official, unmodified WhatsApp APK — no patching, no signature change, no server-side detection.**

```
WhatsApp process starts (official APK, genuine Meta signature)
    ↓
PrivilegeKit-Injector detects new PID via /proc (1ms scan)
    ↓
Inject module DEX via process_vm_writev (Shizuku UID 2000)
    ↓
Module hooks Instrumentation.callApplicationOnCreate()
    ↓
WhatsApp Application.onCreate() fires — hooks already active
    ↓
Server sees genuine APK certificate ✅  No ban detection ✅
```

Key insight: WaEnhancer hooks `Instrumentation.callApplicationOnCreate()`, not class-load-time methods. This means injection can happen **after** the process forks but **before** `Application.onCreate()` completes — a ~200-500ms window that `process_vm_writev` can hit reliably.

---

## Components

### `injector/` — PrivilegeKit-Injector
Native service running as Shizuku plugin. Monitors `/proc` for target process PIDs, injects module DEX via `process_vm_writev`, activates the Xposed bridge inside the running process.

**Key files:**
- `ProcessWatcher.kt` — `/proc` PID scanner at 1ms interval
- `DexInjector.kt` — `process_vm_writev` DEX loader
- `XposedBridgeActivator.kt` — initialises hooks inside target process

### `compat/` — PrivilegeKit-Compat  
Android library fixing 4 failure points that cause WaEnhancer to fail in non-Zygisk environments.

| Failure | Fix |
|---|---|
| `initZygote()` never called | `ZygoteInitShim` — synthetic `StartupParam` with real module path |
| `XSharedPreferences` SELinux blocked | `EmbeddedPreferencesBridge` — in-process `SharedPreferences` |
| `createPackageContext()` fails | `InProcessModuleContext` — synthetic Context backed by host app |
| `HookProvider` IPC fails | `DirectHookBinder` — direct class reflection, no ContentProvider needed |

### `manager/` — PrivilegeKit Manager
Android app (Shizuku-powered) for:
- Enabling/disabling injection for specific target apps
- Managing which modules inject into which apps  
- Syncing module preferences to injected processes
- Monitoring injection status

---

## Proof of Concept

**Target:** WaEnhancer running on Samsung Galaxy A25 (SM-A256E)
- Locked bootloader
- Unrooted
- Android 16 / One UI 8
- Official WhatsApp APK (unmodified)

**Status:** Research phase — injector timing window under investigation.

---

## Research Notes

Full technical analysis in [`docs/`](docs/):
- [`WAENHANCER_LSPATCH_FAILURE_ANALYSIS.md`](docs/WAENHANCER_LSPATCH_FAILURE_ANALYSIS.md) — Exact failure points with source references
- [`INJECTION_TIMING.md`](docs/INJECTION_TIMING.md) — `process_vm_writev` window analysis
- [`SELINUX_SURFACE.md`](docs/SELINUX_SURFACE.md) — Samsung A25 SELinux attack surface mapping
- [`CVE_2026_43499_A25_PORT.md`](docs/CVE_2026_43499_A25_PORT.md) — A25 kernel exploit port notes

---

## Requirements

- Android 10+ (API 29+)
- [Shizuku](https://github.com/RikkaApps/Shizuku) running (via wireless ADB or pre-rooted device)
- Target module APK installed

**No root required. No bootloader unlock required. No APK modification.**

---

## Building

```bash
git clone https://github.com/fdavids77/PrivilegeKit
cd PrivilegeKit
./gradlew :manager:assembleDebug
./gradlew :injector:assembleDebug
```

---

## Contributing

This is active research. PRs welcome especially for:
- Android 16 `process_vm_writev` compatibility testing
- Additional module compat shims
- A25 / Exynos 1280 specific testing
- Alternative injection timing approaches

See [`CONTRIBUTING.md`](CONTRIBUTING.md).

---

## Disclaimer

This project is for **security research and educational purposes only**. Using modified or injected clients may violate app Terms of Service. Use at your own risk. The authors are not responsible for account bans or any other consequences.

---

## Authors

- [@fdavids77](https://github.com/fdavids77) — Initial research, architecture

---

## License

GPL-3.0 — see [LICENSE](LICENSE)
