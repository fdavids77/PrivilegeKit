package com.fdavids77.privilegekit.compat

import android.content.Context
import android.content.SharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * FAILURE POINT 2 FIX — Preferences without SELinux/root
 *
 * WaEnhancer reads preferences via XSharedPreferences which requires
 * world-readable files (needs root via makeWorldReadable()).
 *
 * It has a RemotePreferences fallback, but that requires HookProvider
 * ContentProvider to be running (Failure Point 4).
 *
 * In PrivilegeKit embedded mode we can do better:
 * Since the module runs IN the same process as WhatsApp, we can use
 * Android's standard SharedPreferences API via a Context that has
 * access to the module's data directory — no SELinux crossing needed.
 *
 * Strategy: Hook XSharedPreferences.reload() and getAll() to serve
 * data from an in-process SharedPreferences backed by a local file
 * that PrivilegeKit syncs from the manager UI via ContentProvider.
 */
object EmbeddedPreferencesBridge {

    private var bridgePrefs: SharedPreferences? = null
    private const val PREFS_NAME = "com.wmods.wppenhacer_preferences"

    /**
     * Initialize with a writable context (WhatsApp's context is fine —
     * we store the prefs file in WhatsApp's data dir under a subdir).
     */
    fun init(hostContext: Context, modulePackageName: String) {
        try {
            // Store in WhatsApp's files dir — no cross-process SELinux issue
            val prefsFile = hostContext.getSharedPreferences(
                "privilegekit_module_${modulePackageName.replace('.', '_')}",
                Context.MODE_PRIVATE
            )
            bridgePrefs = prefsFile
            XposedBridge.log("[PrivilegeKit] EmbeddedPreferencesBridge initialised")
        } catch (t: Throwable) {
            XposedBridge.log("[PrivilegeKit] Failed to init prefs bridge: ${t.message}")
        }
    }

    /**
     * Hook XSharedPreferences to serve from our in-process prefs.
     * This patches Failure Point 2 at the source.
     */
    fun installXSharedPreferencesHook() {
        try {
            val xspClass = de.robv.android.xposed.XSharedPreferences::class.java

            // Hook reload() to be a no-op (we manage sync ourselves)
            XposedHelpers.findAndHookMethod(
                xspClass, "reload",
                object : de.robv.android.xposed.XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val xsp = param.thisObject as de.robv.android.xposed.XSharedPreferences
                        // Only intercept WaEnhancer's prefs
                        if (xsp.file?.name?.contains("wppenhacer") == true) {
                            param.result = null // suppress original reload
                        }
                    }
                }
            )

            // Hook getAll() to serve from bridge prefs
            XposedHelpers.findAndHookMethod(
                xspClass, "getAll",
                object : de.robv.android.xposed.XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val xsp = param.thisObject as de.robv.android.xposed.XSharedPreferences
                        if (xsp.file?.name?.contains("wppenhacer") == true) {
                            param.result = bridgePrefs?.all ?: emptyMap<String, Any>()
                        }
                    }
                }
            )

            XposedBridge.log("[PrivilegeKit] XSharedPreferences hooks installed")
        } catch (t: Throwable) {
            XposedBridge.log("[PrivilegeKit] Failed to hook XSharedPreferences: ${t.message}")
        }
    }

    /**
     * Sync preferences from the manager UI into the bridge store.
     * Called via Shizuku or broadcast from WaEnhancer manager activity.
     */
    fun syncFromManager(prefs: Map<String, Any?>) {
        val editor = bridgePrefs?.edit() ?: return
        prefs.forEach { (key, value) ->
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> @Suppress("UNCHECKED_CAST")
                    editor.putStringSet(key, value as Set<String>)
                null -> editor.remove(key)
            }
        }
        editor.apply()
        XposedBridge.log("[PrivilegeKit] Preferences synced: ${prefs.size} keys")
    }

    fun getBoolean(key: String, default: Boolean = false) =
        bridgePrefs?.getBoolean(key, default) ?: default

    fun getString(key: String, default: String? = null) =
        bridgePrefs?.getString(key, default) ?: default
}
