# PrivilegeKit Research — WaEnhancer/LSPatch Failure Analysis
## fdavids77 | 2026-08-05

---

## Background

WaEnhancer fails silently when loaded via LSPatch on an unrooted device.
The GitHub issue #392 went unanswered. This document maps every failure point
from source analysis and proposes fixes.

---

## Architecture Overview

### Normal LSPosed flow (rooted):
```
Boot → Zygote starts → Zygisk hooks Zygote → LSPosed loaded →
initZygote() fires → WhatsApp forks → handleLoadPackage() fires →
WaEnhancer hooks active inside WhatsApp process
```

### LSPatch flow (unrooted):
```
WhatsApp APK patched → WaEnhancer APK embedded as asset →
App starts → LSPatch loader extracts + loads module DEX →
handleLoadPackage() fires → WaEnhancer hooks run
```

### Key difference:
LSPatch fires `handleLoadPackage()` but NEVER fires `initZygote()`.
WaEnhancer depends on both.

---

## Failure Point 1 — initZygote() Never Called

### Source:
`WppXposed.kt` implements `IXposedHookZygoteInit`:
```kotlin
override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
    MODULE_PATH = startupParam.modulePath  // ← NEVER SET in LSPatch
}
```

`MODULE_PATH` is used later in `handleInitPackageResources()`:
```kotlin
val modRes = XModuleResources.createInstance(MODULE_PATH, resparam.res)
```

If `MODULE_PATH` is null → `XModuleResources.createInstance()` crashes →
all resource injection fails → UI elements missing, themes broken.

### Fix:
In LSPatch embedded mode, set `MODULE_PATH` to the cached APK path
that `LocalApplicationService` already knows:
```
context.getCacheDir() + "/lspatch/" + packageName + "/" + crc + ".apk"
```
The fix goes in LSPatch's `LocalApplicationService` — call a synthetic
`initZygote()` with the module's cache path before `handleLoadPackage()`.

---

## Failure Point 2 — XSharedPreferences Unreadable

### Source:
`WppXposed.kt`:
```kotlin
XSharedPreferences(
    BuildConfig.APPLICATION_ID,
    BuildConfig.APPLICATION_ID + "_preferences"
).apply {
    makeWorldReadable()   // ← requires root in modern Android
    reload()
}
```

`FeatureLoader.kt` `getPreferences()`:
```kotlin
val fileCanRead = SELinuxHelper.getAppDataFileService()
    .checkFileAccess(pref.file.absolutePath, 4)
if (fileCanRead) return pref
// Falls back to RemotePreferences if unreadable
```

WaEnhancer HAS a fallback to `RemotePreferences`. However this fallback
only works if WhatsApp can reach WaEnhancer's `ContentProvider` —
which fails due to Failure Point 3.

### Fix:
RemotePreferences fallback is already implemented correctly.
Fixing Failure Point 3 fixes this transitively.

---

## Failure Point 3 — createPackageContext() Blocked

### Source:
`FeatureLoader.kt` `initializeModuleContext()`:
```kotlin
val context = mApp!!.createPackageContext(
    BuildConfig.APPLICATION_ID,   // = "com.wmods.wppenhacer"
    Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
)
```

This call tries to access WaEnhancer's package from inside WhatsApp's
process. On Android 11+ (API 30+), `shouldFilterApplication()` in
PackageManagerService blocks cross-app package visibility unless:
- The target app declares a `<queries>` element, OR
- The calling app has `QUERY_ALL_PACKAGES` permission, OR
- Both apps share a signature

In LSPatch mode, WaEnhancer is NOT installed as a separate package.
It's embedded inside the patched WhatsApp APK as an asset.
So `createPackageContext("com.wmods.wppenhacer")` fails with
`PackageManager.NameNotFoundException`.

This throws the localized string:
```kotlin
throw PackageManager.NameNotFoundException(
    Utils.application.getString(R.string.alert_module_notfound)
)
```
Which shows "Module not found" in the WaEnhancer UI.

### Fix Options:

**Option A — Context from embedded module (preferred):**
Since the module DEX is loaded into WhatsApp's ClassLoader by LSPatch,
create a synthetic Context backed by WhatsApp's own context but with
the module's resource path:
```kotlin
// In PrivilegeKit shim:
val moduleContext = ContextWrapper(whatsappContext).apply {
    // Override getResources() to load from embedded module APK path
    // Override getPackageName() to return module package name
}
```

**Option B — LSPatch provides module context via service:**
`LocalApplicationService` knows the module's cache path.
Add a `getModuleContext(packageName)` method to `ILSPApplicationService`
that returns a pre-built Context for the module.

---

## Failure Point 4 — HookProvider ContentProvider Unreachable

### Source:
`ScopeHook.java` routes around package visibility by hooking
`com.android.providers.settings.SettingsProvider` at the system level
and using it as a proxy to call WaEnhancer's `HookProvider`:

```java
// Inside system_server hook, from WhatsApp process:
var uri = Uri.parse("content://" + BuildConfig.APPLICATION_ID + ".hookprovider");
return context.getContentResolver().call(uri, "getHookBinder", null, null);
```

This requires:
1. `ScopeHook.hookService()` fired — needs `android` package hook → needs Zygisk
2. WaEnhancer installed as a separate package with a running ContentProvider

In LSPatch mode: neither condition is met.
- No Zygisk → no `android` package hook → `hookService()` never fires
- WaEnhancer not installed as package → no ContentProvider process

The fallback `hookSettings()` also requires hooking
`com.android.providers.settings` — again needs Zygisk.

### Fix:
Since in LSPatch/PrivilegeKit mode the module runs INSIDE WhatsApp's
process, cross-process IPC via ContentProvider is unnecessary.
The `HookBinder` can be accessed directly:

```kotlin
// In PrivilegeKit shim — synthetic HookProvider bridge:
// Instead of ContentProvider IPC, use direct class reference:
val hookBinderClass = Class.forName(
    "com.wmods.wppenhacer.xposed.bridge.HookBinder",
    true,
    moduleClassLoader
)
val hookBinder = hookBinderClass.getField("INSTANCE").get(null)
// Inject hookBinder directly into WaEnhancer's service registry
```

This works because LSPatch loads the module DEX into WhatsApp's
ClassLoader — so both are in the same process and direct access works.

---

## The Core Insight

WaEnhancer was designed with a clean separation:
- **WaEnhancer APK** = module manager UI + preferences
- **WppXposed.kt** = hooks running inside WhatsApp process

Communication between them was designed for LSPosed where they're
separate packages with IPC. In LSPatch they're co-located in the
same process, making IPC unnecessary — but the IPC code still runs
and fails because the endpoint doesn't exist.

**The fix is not to port WaEnhancer to LSPatch.
The fix is to build a compatibility shim that satisfies WaEnhancer's
assumptions from within the same process.**

---

## PrivilegeKit Architecture

```
┌─────────────────────────────────────────────────────┐
│  WhatsApp (patched APK)                             │
│                                                     │
│  ┌─────────────────────────────────────────────┐   │
│  │  PrivilegeKit-Compat Shim                   │   │
│  │                                             │   │
│  │  ✓ Synthetic initZygote() with module path  │   │
│  │  ✓ In-process module Context               │   │
│  │  ✓ Direct HookBinder access (no IPC)       │   │
│  │  ✓ Preference bridge (no SELinux needed)   │   │
│  └─────────────────────────────────────────────┘   │
│                                                     │
│  ┌─────────────────────────────────────────────┐   │
│  │  WaEnhancer Module DEX (embedded asset)     │   │
│  │  - WppXposed.kt hooks fire normally         │   │
│  │  - FeatureLoader initialises correctly      │   │
│  │  - All features active                      │   │
│  └─────────────────────────────────────────────┘   │
└─────────────────────────────────────────────────────┘
```

## Build Plan

### Phase 1 — PrivilegeKit-Compat (this document)
Android library that wraps LSPatch's module loading with shims
for all 4 failure points.

### Phase 2 — Proof of concept
Patch WhatsApp APK using modified LSPatch with PrivilegeKit-Compat
embedded. Verify WaEnhancer features working on unrooted A25.

### Phase 3 — PrivilegeKit-Core
Abstract the privilege vector detection (Shizuku, Dhizuku, CVE, 
DeviceOwner) behind a unified API.

### Phase 4 — PrivilegeKit-Injector
Pre-fork injection via /proc/pid/mem during CVE window.
Enables modules requiring class-load-time hooks without patching APKs.

---

## Files to Modify

### In LSPatch (fork):
- `patch-loader/.../LocalApplicationService.java`
  → Add `getModuleContext()`, call synthetic `initZygote()`
- `patch-loader/.../LSPLoader.java`  
  → Pass module cache path to `initZygote()` before `callAll()`

### New file — PrivilegeKit-Compat:
- `InProcessModuleContext.kt` — synthetic Context for embedded module
- `DirectHookBinder.kt` — bypass ContentProvider IPC
- `EmbeddedPreferencesBridge.kt` — in-process SharedPreferences
- `ZygoteInitShim.kt` — synthetic StartupParam with module path

### In WaEnhancer (fork — minimal changes):
- `FeatureLoader.kt` — accept injected Context from PrivilegeKit
- `ScopeHook.java` — detect embedded mode, skip IPC path
