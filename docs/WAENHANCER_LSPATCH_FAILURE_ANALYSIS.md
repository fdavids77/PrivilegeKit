# WaEnhancer + LSPatch Failure Analysis

Source-level analysis of exactly why WaEnhancer fails when loaded via LSPatch.

## TL;DR

LSPatch patches the target APK and embeds the module. This triggers WhatsApp's
server-side ban detection because the APK signature changes. Even if ban detection
is bypassed, 4 internal failures prevent WaEnhancer from initialising correctly.

**PrivilegeKit's approach: don't patch the APK at all.**

## Server-Side Ban Detection

WhatsApp uses 3 detection layers:

### Layer 1 — APK certificate hash in Noise Protocol handshake
WhatsApp's encrypted XMPP connection (Noise Protocol) includes a `cert_hash`
field derived from the signing certificate. LSPatch re-signs with a different key
→ hash mismatch → server shows "download official app" banner.

### Layer 2 — Play Integrity API
WhatsApp calls Play Integrity on connection. A patched APK fails
`MEETS_BASIC_INTEGRITY` (signature ≠ Play Store). Even with PIF spoofing,
the APK-level check is separate from device-level attestation.

### Layer 3 — KeyStore attestation (partially bypassed by HookBL)
`HookBL.java` in WaEnhancer already hooks `KeyStore` certificate chain responses
and replaces them with spoofed certificates. This addresses Layer 3 but not 1 or 2.

**Result: LSPatch approach is fundamentally incompatible with WhatsApp.**

## Internal Failures (even if ban bypassed)

### Failure 1 — `initZygote()` never called

**Source:** `WppXposed.kt`
```kotlin
override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
    MODULE_PATH = startupParam.modulePath  // Never set in LSPatch mode
}
```
`MODULE_PATH` is used by `handleInitPackageResources()` to load module resources
via `XModuleResources.createInstance(MODULE_PATH, resparam.res)`. When null, all
resource injection (UI strings, drawables) fails silently.

**Fix:** `ZygoteInitShim.kt` — synthetic `StartupParam` with real cached APK path.

### Failure 2 — `XSharedPreferences` SELinux blocked

**Source:** `WppXposed.getPref()`:
```kotlin
XSharedPreferences(APPLICATION_ID, APPLICATION_ID + "_preferences")
    .apply { makeWorldReadable() }  // Requires root on Android 10+
```

`FeatureLoader.getPreferences()` has a `RemotePreferences` fallback but it
requires the `HookProvider` ContentProvider — which fails (see Failure 4).

**Fix:** `EmbeddedPreferencesBridge.kt` — in-process `SharedPreferences`.

### Failure 3 — `createPackageContext()` blocked by package visibility

**Source:** `FeatureLoader.initializeModuleContext()`:
```kotlin
mApp.createPackageContext(
    "com.wmods.wppenhacer",
    CONTEXT_INCLUDE_CODE or CONTEXT_IGNORE_SECURITY
)
```

Android 11+ `shouldFilterApplication()` blocks cross-package visibility unless
explicitly declared. In LSPatch mode, WaEnhancer isn't installed as a separate
package, so `PackageManager.NameNotFoundException` is thrown, displaying
"Module not found" in the UI.

**Fix:** `InProcessModuleContext.kt` — synthetic Context backed by host app.

### Failure 4 — `HookProvider` ContentProvider IPC fails

**Source:** `ScopeHook.java`:
```java
// Requires: (1) Zygisk hook on SettingsProvider, (2) WaEnhancer installed as package
var uri = Uri.parse("content://" + APPLICATION_ID + ".hookprovider");
context.getContentResolver().call(uri, "getHookBinder", null, null);
```

Both conditions require root/Zygisk. In LSPatch mode: no Zygisk, no separate package.

**Fix:** `DirectHookBinder.kt` — direct class reflection to `HookBinder` singleton.
Since both module and host are in the same process in injection mode, IPC is unnecessary.

## The Correct Approach

**Inject into the unmodified official APK via `process_vm_writev`.**

- Official APK → genuine Meta signing certificate → no server-side detection
- `process_vm_writev` from Shizuku (UID 2000) → no root needed
- WaEnhancer hooks `Instrumentation.callApplicationOnCreate()` → not class-load-time
- Injection window: ~200-500ms between process fork and `Application.onCreate()`
- PrivilegeKit-Compat shims fix the 4 internal failures in the injected context
