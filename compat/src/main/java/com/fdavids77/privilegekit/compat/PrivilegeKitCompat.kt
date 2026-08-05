package com.fdavids77.privilegekit.compat

import android.content.Context
import com.fdavids77.privilegekit.compat.bridge.DirectHookBinder
import de.robv.android.xposed.IXposedHookInitPackageResources
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * PrivilegeKit-Compat — Main Orchestrator
 *
 * Drop-in replacement for LSPatch's module loader.
 * Fixes all 4 WaEnhancer failure points before firing module hooks.
 *
 * Usage in LSPatch fork (LocalApplicationService + LSPLoader):
 *
 *   val compat = PrivilegeKitCompat(context, module, moduleApkPath, moduleClassLoader)
 *   compat.apply()
 *   LSPLoader.initModules(loadedApk)
 */
class PrivilegeKitCompat(
    private val hostContext: Context,
    private val module: Any,               // The module instance (WppXposed)
    private val moduleApkPath: String,     // Path to extracted module APK
    private val moduleClassLoader: ClassLoader,
    private val modulePackageName: String
) {

    fun apply() {
        XposedBridge.log("[PrivilegeKit] Applying compat shims for: $modulePackageName")

        // Fix 1 — Synthetic initZygote
        applyZygoteInitFix()

        // Fix 2 — XSharedPreferences bridge
        applyPreferencesFix()

        // Fix 3 — ContentResolver.call intercept for hookprovider
        applyHookBinderFix()

        // Fix 4 — Patch FeatureLoader.initializeModuleContext()
        applyModuleContextFix()

        XposedBridge.log("[PrivilegeKit] All compat shims applied")
    }

    private fun applyZygoteInitFix() {
        if (module is IXposedHookZygoteInit) {
            ZygoteInitShim.fireInitZygote(module, moduleApkPath)
        } else {
            XposedBridge.log("[PrivilegeKit] Module does not implement IXposedHookZygoteInit, skipping")
        }
    }

    private fun applyPreferencesFix() {
        EmbeddedPreferencesBridge.init(hostContext, modulePackageName)
        EmbeddedPreferencesBridge.installXSharedPreferencesHook()
    }

    private fun applyHookBinderFix() {
        DirectHookBinder.init(moduleClassLoader)
        DirectHookBinder.installContentResolverHook()
    }

    private fun applyModuleContextFix() {
        // Hook FeatureLoader.initializeModuleContext() to use our
        // in-process context instead of createPackageContext()
        try {
            val featureLoaderClass = Class.forName(
                "com.wmods.wppenhacer.xposed.core.FeatureLoader",
                true,
                moduleClassLoader
            )

            de.robv.android.xposed.XposedHelpers.findAndHookMethod(
                featureLoaderClass,
                "initializeModuleContext",
                object : de.robv.android.xposed.XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        XposedBridge.log("[PrivilegeKit] Intercepting initializeModuleContext()")

                        // Find the R.style.AppTheme resource ID from the module
                        val themeResId = resolveThemeResId()

                        val moduleContext = InProcessModuleContext.create(
                            hostContext = hostContext,
                            modulePackageName = modulePackageName,
                            moduleApkPath = moduleApkPath,
                            moduleClassLoader = moduleClassLoader,
                            themeResId = themeResId
                        )

                        // Inject into FeatureLoader.moduleContext companion field
                        val companionClass = Class.forName(
                            "com.wmods.wppenhacer.xposed.core.FeatureLoader\$Companion",
                            true,
                            moduleClassLoader
                        )
                        val moduleContextField = featureLoaderClass.getDeclaredField("moduleContext")
                        moduleContextField.isAccessible = true
                        moduleContextField.set(null, moduleContext)

                        XposedBridge.log("[PrivilegeKit] moduleContext injected successfully")
                        param.result = null // suppress original method
                    }
                }
            )
            XposedBridge.log("[PrivilegeKit] FeatureLoader.initializeModuleContext() hooked")
        } catch (t: Throwable) {
            XposedBridge.log("[PrivilegeKit] Failed to hook initializeModuleContext: ${t.message}")
            XposedBridge.log(t)
        }
    }

    private fun resolveThemeResId(): Int {
        return try {
            val rStyleClass = Class.forName("com.wmods.wppenhacer.R\$style", true, moduleClassLoader)
            val field = rStyleClass.getDeclaredField("AppTheme")
            field.isAccessible = true
            field.getInt(null)
        } catch (_: Throwable) {
            0 // fallback — no theme
        }
    }

    companion object {
        /**
         * Detect if we're running in embedded/LSPatch mode
         * (as opposed to normal Zygisk/LSPosed mode).
         */
        fun isEmbeddedMode(): Boolean {
            return try {
                // In embedded mode, the Zygisk bridge is not present
                val bridgeClass = Class.forName("com.android.internal.os.ZygoteInit")
                false // If we can find ZygoteInit context, we might be in Zygisk
            } catch (_: ClassNotFoundException) {
                true
            } catch (_: Throwable) {
                // Check for LSPatch-specific marker
                try {
                    Class.forName("org.lsposed.lspatch.loader.LSPLoader")
                    true
                } catch (_: ClassNotFoundException) {
                    false
                }
            }
        }
    }
}
