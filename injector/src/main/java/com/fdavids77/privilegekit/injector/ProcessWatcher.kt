package com.fdavids77.privilegekit.injector

import android.util.Log
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * ProcessWatcher — monitors /proc for new target process PIDs.
 *
 * Scans /proc every 1ms looking for new processes matching target package names.
 * When a new PID is detected, fires the injection callback immediately.
 *
 * Why /proc scanning at 1ms:
 * - Android creates /proc/<pid>/ as soon as the process forks from Zygote
 * - The process then loads dalvik/ART, which takes ~50-100ms
 * - Application.onCreate() fires after another ~100-400ms
 * - We have a large window between fork and hook firing
 * - 1ms scan interval catches the process early in that window
 */
class ProcessWatcher(
    private val targetPackages: Set<String>,
    private val onNewProcess: (pid: Int, packageName: String) -> Unit
) {

    private val knownPids = ConcurrentHashMap<Int, String>()
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "PrivilegeKit-ProcWatcher").also { it.isDaemon = true }
    }
    private var watchFuture: ScheduledFuture<*>? = null

    fun start() {
        Log.i(TAG, "Starting ProcessWatcher for: $targetPackages")
        watchFuture = executor.scheduleAtFixedRate(
            ::scanProc,
            0L,
            SCAN_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        )
    }

    fun stop() {
        watchFuture?.cancel(false)
        executor.shutdown()
        Log.i(TAG, "ProcessWatcher stopped")
    }

    private fun scanProc() {
        try {
            val procDir = File("/proc")
            val currentPids = mutableSetOf<Int>()

            procDir.listFiles { f ->
                f.isDirectory && f.name.all { it.isDigit() }
            }?.forEach { pidDir ->
                val pid = pidDir.name.toIntOrNull() ?: return@forEach
                currentPids.add(pid)

                // Skip already-known PIDs
                if (knownPids.containsKey(pid)) return@forEach

                // Read /proc/<pid>/cmdline to get package name
                val cmdline = readCmdline(pid) ?: return@forEach

                // Match against target packages
                for (pkg in targetPackages) {
                    if (cmdline == pkg || cmdline.startsWith("$pkg:")) {
                        Log.i(TAG, "New target process detected: $pkg (PID $pid)")
                        knownPids[pid] = pkg
                        // Fire callback on a separate thread to not block scanner
                        Thread {
                            onNewProcess(pid, pkg)
                        }.also { it.name = "PrivilegeKit-Injector-$pid"; it.start() }
                        break
                    }
                }
            }

            // Clean up dead PIDs
            val deadPids = knownPids.keys - currentPids
            deadPids.forEach { knownPids.remove(it) }

        } catch (e: Exception) {
            // /proc scanning can throw intermittently — ignore silently
            Log.v(TAG, "scanProc error (expected): ${e.message}")
        }
    }

    private fun readCmdline(pid: Int): String? {
        return try {
            File("/proc/$pid/cmdline")
                .readText()
                .trimEnd('\u0000')  // cmdline is null-terminated
                .trim()
                .takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null // Process may have died between listing and reading
        }
    }

    companion object {
        private const val TAG = "PrivilegeKit/ProcWatcher"
        private const val SCAN_INTERVAL_MS = 1L // 1ms = 1000 scans/second
    }
}
