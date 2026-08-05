package com.fdavids77.privilegekit.compat.bridge

import android.os.Bundle
import android.os.IBinder
import de.robv.android.xposed.XposedBridge

/**
 * FAILURE POINT 4 FIX — Direct HookBinder access
 *
 * WaEnhancer communicates settings from the module manager UI to the
 * hooks running inside WhatsApp via a ContentProvider IPC chain:
 *
 *   WhatsApp process → SettingsProvider (hooked) →
 *   WaEnhancer process ContentProvider (HookProvider) →
 *   HookBinder IBinder returned
 *
 * This requires:
 *   1. Zygisk hook on system_server's SettingsProvider ← NOT available without root
 *   2. WaEnhancer installed as separate package ← NOT the case in LSPatch mode
 *
 * In LSPatch/PrivilegeKit mode, the module DEX runs INSIDE WhatsApp's
 * process. The HookBinder singleton is directly accessible via reflection
 * on the module's ClassLoader — no IPC needed.
 *
 * We intercept the ContentResolver.call() that ScopeHook makes and
 * return the binder directly from the in-process class.
 */
object DirectHookBinder {

    private var cachedBinder: IBinder? = null
    private var moduleClassLoader: ClassLoader? = null

    fun init(classLoader: ClassLoader) {
        moduleClassLoader = classLoader
        XposedBridge.log("[PrivilegeKit] DirectHookBinder initialised")
    }

    /**
     * Returns a Bundle containing the HookBinder, exactly mimicking
     * what WaEnhancer's HookProvider.call("getHookBinder") returns.
     * Call this from within FeatureLoader's initializeModuleContext()
     * replacement to pre-cache the binder.
     */
    fun getHookBinderBundle(): Bundle? {
        return try {
            val binder = resolveHookBinder() ?: return null
            Bundle().apply {
                putBinder("binder", binder)
            }
        } catch (t: Throwable) {
            XposedBridge.log("[PrivilegeKit] DirectHookBinder.getHookBinderBundle failed: ${t.message}")
            null
        }
    }

    private fun resolveHookBinder(): IBinder? {
        cachedBinder?.let { return it }

        val loader = moduleClassLoader ?: run {
            XposedBridge.log("[PrivilegeKit] moduleClassLoader not set")
            return null
        }

        return try {
            // WaEnhancer's HookBinder is a Kotlin object (singleton)
            // accessible as HookBinder.INSTANCE or via the companion
            val hookBinderClass = Class.forName(
                "com.wmods.wppenhacer.xposed.bridge.HookBinder",
                true,
                loader
            )

            // Kotlin objects expose their singleton via INSTANCE field
            val instanceField = hookBinderClass.getDeclaredField("INSTANCE")
            instanceField.isAccessible = true
            val binder = instanceField.get(null) as? IBinder

            if (binder != null) {
                cachedBinder = binder
                XposedBridge.log("[PrivilegeKit] HookBinder resolved directly: $binder")
            }
            binder
        } catch (t: Throwable) {
            XposedBridge.log("[PrivilegeKit] Failed to resolve HookBinder: ${t.message}")
            null
        }
    }

    /**
     * Hook point — install this as a ContentResolver.call() interceptor
     * so that when ScopeHook calls:
     *   context.getContentResolver().call(hookProviderUri, "getHookBinder", ...)
     * we return our in-process bundle instead of attempting cross-process IPC.
     */
    fun installContentResolverHook() {
        try {
            de.robv.android.xposed.XposedHelpers.findAndHookMethod(
                android.content.ContentResolver::class.java,
                "call",
                String::class.java,    // authority
                String::class.java,    // method
                String::class.java,    // arg
                Bundle::class.java,    // extras
                object : de.robv.android.xposed.XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val authority = param.args[0] as? String ?: return
                        val method = param.args[1] as? String ?: return
                        // Intercept only WaEnhancer's hookprovider calls
                        if (authority.contains("hookprovider") && method == "getHookBinder") {
                            XposedBridge.log("[PrivilegeKit] Intercepted hookprovider.call → using DirectHookBinder")
                            param.result = getHookBinderBundle()
                        }
                    }
                }
            )
            XposedBridge.log("[PrivilegeKit] ContentResolver.call() hook installed")
        } catch (t: Throwable) {
            XposedBridge.log("[PrivilegeKit] Failed to hook ContentResolver.call: ${t.message}")
        }
    }
}
