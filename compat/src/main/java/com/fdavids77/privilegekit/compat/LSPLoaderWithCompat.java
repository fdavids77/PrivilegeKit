package com.fdavids77.privilegekit.compat;

import android.app.ActivityThread;
import android.app.LoadedApk;
import android.content.Context;
import android.content.res.XResources;

import org.lsposed.lspd.models.Module;

import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedInit;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * PrivilegeKit-enhanced replacement for LSPatch's LSPLoader.
 *
 * Drop this into the LSPatch fork in place of the original LSPLoader.
 * It applies PrivilegeKit compat shims before firing module hooks,
 * fixing all 4 WaEnhancer failure points.
 *
 * Original LSPLoader.initModules() fires handleLoadPackage() directly.
 * This version:
 *   1. Instantiates the module entry point
 *   2. Applies PrivilegeKit shims (fixes 1-4)
 *   3. Then fires handleLoadPackage() as normal
 */
public class LSPLoaderWithCompat {

    private static final String TAG = "PrivilegeKit/LSPLoader";

    public static void initModules(LoadedApk loadedApk, Context hostContext) {
        XposedInit.loadedPackagesInProcess.add(loadedApk.getPackageName());
        XResources.setPackageNameForResDir(loadedApk.getPackageName(), loadedApk.getResDir());

        XC_LoadPackage.LoadPackageParam lpparam = new XC_LoadPackage.LoadPackageParam(
                XposedBridge.sLoadedPackageCallbacks);
        lpparam.packageName = loadedApk.getPackageName();
        lpparam.processName = ActivityThread.currentProcessName();
        lpparam.classLoader = loadedApk.getClassLoader();
        lpparam.appInfo = loadedApk.getApplicationInfo();
        lpparam.isFirstApplication = true;

        // PrivilegeKit: Apply compat shims for each loaded module
        // LSPatch's LocalApplicationService has the module list
        // We need to call applyCompat() per module before callAll()
        applyCompatShimsForAllModules(hostContext, loadedApk.getClassLoader());

        XC_LoadPackage.callAll(lpparam);
    }

    /**
     * Apply PrivilegeKit compat shims for each embedded module.
     * In LSPatch, modules are stored in assets/lspatch/modules/<pkg>.apk
     * and extracted to cache/lspatch/<pkg>/<crc>.apk.
     *
     * We iterate the loaded modules and apply shims before handleLoadPackage fires.
     */
    private static void applyCompatShimsForAllModules(
            Context hostContext,
            ClassLoader moduleClassLoader
    ) {
        try {
            // Access module list from the application service
            // This mirrors LocalApplicationService.getLegacyModulesList()
            var serviceClass = Class.forName(
                    "org.lsposed.lspatch.service.LocalApplicationService",
                    true,
                    moduleClassLoader
            );

            // Get the current service instance via the loader context
            // (In practice, LocalApplicationService is a singleton per LSPatch instance)
            // The module list is available via the Stub interface

            XposedBridge.log("[" + TAG + "] Applying PrivilegeKit compat shims");

            // For each module entry point registered via XposedInit:
            for (var hookLoadPackage : XposedBridge.sLoadedPackageCallbacks.getSnapshotFromEnd()) {
                if (hookLoadPackage instanceof IXposedHookZygoteInit) {
                    // This module implements initZygote — apply Fix 1
                    String modulePath = resolveModulePath(
                            hostContext,
                            hookLoadPackage.getClass().getClassLoader()
                    );
                    if (modulePath != null) {
                        ZygoteInitShim.INSTANCE.fireInitZygote(
                                (IXposedHookZygoteInit) hookLoadPackage,
                                modulePath
                        );
                    }
                }
            }

            // Apply fixes 2, 3, 4 globally
            String waEnhancerPkg = "com.wmods.wppenhacer";
            String moduleApkPath = resolveModulePath(hostContext, moduleClassLoader);

            if (moduleApkPath != null) {
                PrivilegeKitCompat compat = new PrivilegeKitCompat(
                        hostContext,
                        new Object(), // placeholder — individual module hooks applied above
                        moduleApkPath,
                        moduleClassLoader,
                        waEnhancerPkg
                );
                // Apply only the non-initZygote fixes
                EmbeddedPreferencesBridge.INSTANCE.init(hostContext, waEnhancerPkg);
                EmbeddedPreferencesBridge.INSTANCE.installXSharedPreferencesHook();
                com.fdavids77.privilegekit.compat.bridge.DirectHookBinder.INSTANCE.init(moduleClassLoader);
                com.fdavids77.privilegekit.compat.bridge.DirectHookBinder.INSTANCE.installContentResolverHook();
                XposedBridge.log("[" + TAG + "] Compat shims applied successfully");
            }

        } catch (Throwable t) {
            XposedBridge.log("[" + TAG + "] Failed to apply compat shims: " + t.getMessage());
            XposedBridge.log(t);
        }
    }

    /**
     * Resolve the cached module APK path.
     * LSPatch extracts modules to: cacheDir/lspatch/<packageName>/<crc>.apk
     */
    private static String resolveModulePath(Context context, ClassLoader moduleClassLoader) {
        try {
            // Walk the ClassLoader chain to find the module's DEX path
            var cl = moduleClassLoader;
            while (cl != null) {
                if (cl instanceof dalvik.system.BaseDexClassLoader) {
                    var pathListField = dalvik.system.BaseDexClassLoader.class
                            .getDeclaredField("pathList");
                    pathListField.setAccessible(true);
                    var pathList = pathListField.get(cl);
                    var dexPathField = pathList.getClass().getDeclaredField("dexElements");
                    dexPathField.setAccessible(true);
                    var elements = (Object[]) dexPathField.get(pathList);
                    for (var element : elements) {
                        var dexFileField = element.getClass().getDeclaredField("dexFile");
                        dexFileField.setAccessible(true);
                        // The path is typically available on the element
                        var pathField = element.getClass().getDeclaredField("path");
                        pathField.setAccessible(true);
                        var path = (java.io.File) pathField.get(element);
                        if (path != null && path.getAbsolutePath().contains("lspatch")) {
                            return path.getAbsolutePath();
                        }
                    }
                }
                cl = cl.getParent();
            }
        } catch (Throwable t) {
            XposedBridge.log("[" + TAG + "] resolveModulePath failed: " + t.getMessage());
        }
        // Fallback — search cache dir
        try {
            var lspatchCache = new java.io.File(context.getCacheDir(), "lspatch");
            if (lspatchCache.exists()) {
                for (var dir : lspatchCache.listFiles()) {
                    if (dir.isDirectory()) {
                        for (var file : dir.listFiles()) {
                            if (file.getName().endsWith(".apk")) {
                                return file.getAbsolutePath();
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }
}
