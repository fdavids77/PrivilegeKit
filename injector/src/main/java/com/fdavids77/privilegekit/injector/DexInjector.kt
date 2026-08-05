package com.fdavids77.privilegekit.injector

import android.util.Log
import java.io.File
import java.io.RandomAccessFile

/**
 * DexInjector — loads a DEX file into a running process via process_vm_writev.
 *
 * Mechanism:
 * 1. Allocate anonymous memory in the target process via ptrace POKE (or
 *    by finding an existing anonymous mapping in /proc/<pid>/maps)
 * 2. Write the DEX loader shellcode + module DEX bytes into that memory
 * 3. Redirect execution to the loader via a writable thread stack frame
 *
 * Android 16 / SELinux considerations on A25:
 * - process_vm_writev requires CAP_SYS_PTRACE or same-uid processes
 * - From Shizuku (UID 2000 shell), target must also be accessible
 * - SELinux domain must allow shell → untrusted_app process_vm_writev
 * - This is the key research question — needs empirical testing on A25
 *
 * Alternative if process_vm_writev is blocked:
 * - JVMTI agent injection via /proc/<pid>/fd + dlopen trick
 * - libhook via ld_preload in /proc/<pid>/maps anonymous region
 */
class DexInjector {

    /**
     * Attempt to inject [moduleDexPath] into the process [pid].
     *
     * Returns true if injection succeeded, false if blocked (SELinux/EPERM).
     * On failure, records the errno for diagnostic purposes.
     */
    fun inject(pid: Int, packageName: String, moduleDexPath: String): InjectionResult {
        Log.i(TAG, "Attempting injection into PID $pid ($packageName)")

        // Step 1: Find a suitable anonymous memory region in the target
        val memRegion = findAnonRegion(pid)
            ?: return InjectionResult.Failed(
                pid, packageName,
                "No injectable anonymous memory region found in /proc/$pid/maps"
            )

        Log.i(TAG, "Found anon region: ${memRegion.start.toString(16)}-${memRegion.end.toString(16)}")

        // Step 2: Check if process_vm_writev is viable
        val vmWriteTest = testProcessVmWrite(pid)
        if (!vmWriteTest) {
            Log.w(TAG, "process_vm_writev blocked for PID $pid — SELinux likely preventing shell→untrusted_app")
            return InjectionResult.Blocked(pid, packageName, "process_vm_writev EPERM")
        }

        // Step 3: Load module DEX bytes
        val dexBytes = loadDexBytes(moduleDexPath)
            ?: return InjectionResult.Failed(pid, packageName, "Failed to read DEX: $moduleDexPath")

        Log.i(TAG, "Loaded DEX: ${dexBytes.size} bytes from $moduleDexPath")

        // Step 4: Write DEX loader into target process memory
        val writeResult = nativeInject(
            pid = pid,
            targetAddr = memRegion.start,
            dexBytes = dexBytes,
            dexSize = dexBytes.size
        )

        return if (writeResult == 0) {
            Log.i(TAG, "Injection successful for PID $pid")
            InjectionResult.Success(pid, packageName)
        } else {
            Log.e(TAG, "Native injection failed for PID $pid: errno=$writeResult")
            InjectionResult.Failed(pid, packageName, "native_inject errno=$writeResult")
        }
    }

    /**
     * Find the first anonymous executable/writable region in /proc/<pid>/maps
     * that is large enough to hold our loader shellcode.
     */
    private fun findAnonRegion(pid: Int): MemRegion? {
        return try {
            File("/proc/$pid/maps").bufferedReader().useLines { lines ->
                lines.mapNotNull { line ->
                    parseMapsLine(line)
                }.firstOrNull { region ->
                    // Look for anonymous rwx or rw- regions large enough
                    region.perms.contains('r') &&
                    region.perms.contains('w') &&
                    region.pathname.isEmpty() &&  // anonymous
                    (region.end - region.start) >= MIN_REGION_SIZE
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read /proc/$pid/maps: ${e.message}")
            null
        }
    }

    private fun parseMapsLine(line: String): MemRegion? {
        // Format: start-end perms offset dev inode pathname
        // e.g.: 7f8a000000-7f8b000000 rw-p 00000000 00:00 0
        return try {
            val parts = line.trim().split("\\s+".toRegex())
            if (parts.size < 5) return null
            val (startStr, endStr) = parts[0].split("-")
            val start = startStr.toLong(16)
            val end = endStr.toLong(16)
            val perms = parts[1]
            val pathname = if (parts.size > 5) parts[5] else ""
            MemRegion(start, end, perms, pathname)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Quick test: attempt to write 1 byte to the target process to check
     * if process_vm_writev is permitted from our context.
     * Returns true if permitted, false if EPERM (SELinux blocked).
     */
    private fun testProcessVmWrite(pid: Int): Boolean {
        return nativeTestWrite(pid) == 0
    }

    private fun loadDexBytes(path: String): ByteArray? {
        return try {
            File(path).readBytes()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load DEX from $path: ${e.message}")
            null
        }
    }

    data class MemRegion(
        val start: Long,
        val end: Long,
        val perms: String,
        val pathname: String
    )

    sealed class InjectionResult {
        abstract val pid: Int
        abstract val packageName: String

        data class Success(override val pid: Int, override val packageName: String) : InjectionResult()
        data class Blocked(override val pid: Int, override val packageName: String, val reason: String) : InjectionResult()
        data class Failed(override val pid: Int, override val packageName: String, val reason: String) : InjectionResult()
    }

    companion object {
        private const val TAG = "PrivilegeKit/DexInjector"
        private const val MIN_REGION_SIZE = 4096L * 16  // 64KB minimum

        init {
            System.loadLibrary("privilegekit_injector")
        }
    }

    // Native methods implemented in injector.c
    private external fun nativeInject(
        pid: Int,
        targetAddr: Long,
        dexBytes: ByteArray,
        dexSize: Int
    ): Int  // 0 = success, errno on failure

    private external fun nativeTestWrite(pid: Int): Int  // 0 = permitted
}
