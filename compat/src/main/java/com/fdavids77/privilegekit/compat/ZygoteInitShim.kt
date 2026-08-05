package com.fdavids77.privilegekit.compat

import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XposedBridge

/**
 * FAILURE POINT 1 FIX — Synthetic initZygote()
 *
 * LSPatch never calls initZygote() because there is no Zygote hook.
 * WaEnhancer uses the modulePath from StartupParam to load resources:
 *   MODULE_PATH = startupParam.modulePath
 *   XModuleResources.createInstance(MODULE_PATH, resparam.res)
 *
 * We synthesize a StartupParam with the actual cached APK path
 * that LSPatch extracted into the app's cache directory.
 */
object ZygoteInitShim {

    /**
     * Call this BEFORE LSPLoader.initModules() for each module.
     * [moduleCachePath] = the path LSPatch extracts the module APK to,
     *   typically: context.cacheDir + "/lspatch/<packageName>/<crc>.apk"
     */
    fun fireInitZygote(
        module: IXposedHookZygoteInit,
        moduleCachePath: String
    ) {
        try {
            val param = buildStartupParam(moduleCachePath)
            module.initZygote(param)
            XposedBridge.log("[PrivilegeKit] initZygote fired for: $moduleCachePath")
        } catch (t: Throwable) {
            XposedBridge.log("[PrivilegeKit] initZygote shim failed: ${t.message}")
            XposedBridge.log(t)
        }
    }

    private fun buildStartupParam(modulePath: String): IXposedHookZygoteInit.StartupParam {
        // StartupParam has no public constructor — access via reflection
        val paramClass = IXposedHookZygoteInit.StartupParam::class.java
        val ctor = paramClass.getDeclaredConstructor()
        ctor.isAccessible = true
        val param = ctor.newInstance()

        // Set modulePath field
        val field = paramClass.getDeclaredField("modulePath")
        field.isAccessible = true
        field.set(param, modulePath)

        // startsSystemServer = false (we're not in system server)
        val systemServerField = paramClass.getDeclaredField("startsSystemServer")
        systemServerField.isAccessible = true
        systemServerField.setBoolean(param, false)

        return param
    }
}
