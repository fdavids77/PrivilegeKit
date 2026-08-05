package com.fdavids77.privilegekit.injector

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log

/**
 * InjectionService — the main Shizuku plugin service.
 *
 * Orchestrates the full pipeline:
 *   ProcessWatcher → DexInjector → XposedBridgeActivator
 *
 * Runs as a Shizuku plugin (UID 2000, shell context) giving us
 * process_vm_writev access to untrusted_app processes.
 *
 * Lifecycle:
 * - Started by PrivilegeKit Manager when user enables injection for a target
 * - Watches for new PIDs matching the target package
 * - On detection: injects module DEX, activates Xposed bridge
 * - Runs until stopped by user or target app is uninstalled
 */
class InjectionService : Service() {

    private lateinit var processWatcher: ProcessWatcher
    private val injector = DexInjector()

    // Map of package → module DEX path(s) to inject
    private val injectionConfig = mutableMapOf<String, List<String>>()

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "InjectionService started — UID=${android.os.Process.myUid()}")
        loadConfig()
        startWatcher()
    }

    override fun onDestroy() {
        processWatcher.stop()
        Log.i(TAG, "InjectionService stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun loadConfig() {
        // TODO: Load from shared config written by Manager app
        // For now: hardcode WhatsApp + WaEnhancer for research
        val waEnhancerDex = filesDir.parent + "/cache/lspatch/com.wmods.wppenhacer/*.apk"
        injectionConfig["com.whatsapp"] = listOf(waEnhancerDex)
        injectionConfig["com.whatsapp.w4b"] = listOf(waEnhancerDex)
        Log.i(TAG, "Config loaded: ${injectionConfig.keys}")
    }

    private fun startWatcher() {
        processWatcher = ProcessWatcher(
            targetPackages = injectionConfig.keys,
            onNewProcess = ::handleNewProcess
        )
        processWatcher.start()
        Log.i(TAG, "ProcessWatcher started for: ${injectionConfig.keys}")
    }

    private fun handleNewProcess(pid: Int, packageName: String) {
        Log.i(TAG, "handleNewProcess: $packageName (PID $pid)")

        val moduleDexPaths = injectionConfig[packageName] ?: run {
            Log.w(TAG, "No modules configured for $packageName")
            return
        }

        // Small delay to let the process stabilise after fork
        // Target window: after dalvik init (~50ms) but before Application.onCreate (~300ms)
        Thread.sleep(INJECTION_DELAY_MS)

        moduleDexPaths.forEach { dexPath ->
            val resolvedPath = resolveDexPath(packageName, dexPath)
            if (resolvedPath == null) {
                Log.w(TAG, "Could not resolve DEX path: $dexPath")
                return@forEach
            }

            val result = injector.inject(pid, packageName, resolvedPath)
            when (result) {
                is DexInjector.InjectionResult.Success -> {
                    Log.i(TAG, "✅ Injection successful: $packageName (PID $pid)")
                    // TODO: notify Manager app via broadcast
                }
                is DexInjector.InjectionResult.Blocked -> {
                    Log.w(TAG, "🚫 Injection blocked: ${result.reason}")
                    Log.w(TAG, "SELinux is preventing process_vm_writev from shell→untrusted_app")
                    Log.w(TAG, "This is the key research question for Android 16 on A25")
                    // TODO: Fall back to alternative injection method
                }
                is DexInjector.InjectionResult.Failed -> {
                    Log.e(TAG, "❌ Injection failed: ${result.reason}")
                }
            }
        }
    }

    /**
     * Resolve glob patterns in DEX paths.
     * LSPatch caches modules as: cache/lspatch/<pkg>/<crc>.apk
     */
    private fun resolveDexPath(packageName: String, pathPattern: String): String? {
        if (!pathPattern.contains("*")) return pathPattern
        return try {
            val dir = java.io.File(pathPattern.substringBeforeLast("/"))
            dir.listFiles { f -> f.name.endsWith(".apk") }
                ?.firstOrNull()
                ?.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve DEX path $pathPattern: ${e.message}")
            null
        }
    }

    companion object {
        private const val TAG = "PrivilegeKit/Service"

        /**
         * Injection timing delay after process detection.
         *
         * Too early (0ms): dalvik not yet initialised, DexClassLoader unavailable
         * Too late (>400ms): Application.onCreate() may have already passed the
         *   Instrumentation.callApplicationOnCreate() hook point
         *
         * Research target: 50-100ms on Android 16 / Exynos 1280
         * This value needs empirical tuning on the A25.
         */
        const val INJECTION_DELAY_MS = 80L
    }
}
