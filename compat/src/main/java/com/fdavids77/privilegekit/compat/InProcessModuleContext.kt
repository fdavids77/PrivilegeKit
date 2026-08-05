package com.fdavids77.privilegekit.compat

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Resources
import android.view.ContextThemeWrapper
import de.robv.android.xposed.XposedBridge

/**
 * FAILURE POINT 3 FIX — In-process module Context
 *
 * WaEnhancer calls:
 *   mApp.createPackageContext("com.wmods.wppenhacer", CONTEXT_INCLUDE_CODE)
 *
 * This fails because WaEnhancer is NOT installed as a separate package —
 * it's embedded inside the patched WhatsApp APK as an asset/DEX.
 *
 * We create a synthetic Context that:
 * - Reports the module's package name
 * - Loads resources from the module's cached APK path
 * - Uses the host app's (WhatsApp's) actual process context
 *
 * This satisfies WaEnhancer's FeatureLoader.initializeModuleContext()
 * without requiring a separate installed package.
 */
class InProcessModuleContext(
    private val hostContext: Context,
    private val modulePackageName: String,
    private val moduleApkPath: String,
    private val moduleClassLoader: ClassLoader
) : ContextWrapper(hostContext) {

    private val moduleResources: Resources by lazy {
        buildModuleResources()
    }

    override fun getPackageName(): String = modulePackageName

    override fun getPackageResourcePath(): String = moduleApkPath

    override fun getPackageCodePath(): String = moduleApkPath

    override fun getClassLoader(): ClassLoader = moduleClassLoader

    override fun getResources(): Resources = moduleResources

    override fun getAssets(): AssetManager = moduleResources.assets

    /**
     * The critical override — when WaEnhancer calls createPackageContext()
     * on this context, return 'this' instead of calling through to
     * PackageManager (which would fail with NameNotFoundException).
     */
    override fun createPackageContext(packageName: String, flags: Int): Context {
        return if (packageName == modulePackageName) {
            XposedBridge.log("[PrivilegeKit] Intercepted createPackageContext($packageName) → returning in-process context")
            this
        } else {
            super.createPackageContext(packageName, flags)
        }
    }

    override fun createPackageContextAsUser(packageName: String, flags: Int, user: android.os.UserHandle): Context {
        return if (packageName == modulePackageName) this
        else super.createPackageContextAsUser(packageName, flags, user)
    }

    private fun buildModuleResources(): Resources {
        return try {
            val assetManager = AssetManager::class.java.newInstance()
            val addAssetPath = AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java)
            addAssetPath.isAccessible = true
            addAssetPath.invoke(assetManager, moduleApkPath)

            Resources(
                assetManager,
                hostContext.resources.displayMetrics,
                hostContext.resources.configuration
            ).also {
                XposedBridge.log("[PrivilegeKit] Module resources loaded from: $moduleApkPath")
            }
        } catch (t: Throwable) {
            XposedBridge.log("[PrivilegeKit] Failed to load module resources, falling back to host: ${t.message}")
            hostContext.resources
        }
    }

    companion object {
        /**
         * Factory — wraps in ContextThemeWrapper to satisfy WaEnhancer's
         * android.view.ContextThemeWrapper(context, R.style.AppTheme) call.
         * We use the module's own theme resource ID via reflection.
         */
        fun create(
            hostContext: Context,
            modulePackageName: String,
            moduleApkPath: String,
            moduleClassLoader: ClassLoader,
            themeResId: Int = 0
        ): Context {
            val base = InProcessModuleContext(
                hostContext, modulePackageName, moduleApkPath, moduleClassLoader
            )
            return if (themeResId != 0) {
                ContextThemeWrapper(base, themeResId)
            } else {
                base
            }
        }
    }
}
