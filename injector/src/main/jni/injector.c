#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <unistd.h>
#include <sys/uio.h>
#include <sys/ptrace.h>
#include <android/log.h>

#define TAG "PrivilegeKit/native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  TAG, __VA_ARGS__)

/**
 * Test if process_vm_writev is permitted for the target PID.
 *
 * We write 1 byte to the target's stack (from /proc/<pid>/maps stack region).
 * If EPERM → SELinux is blocking shell→untrusted_app process_vm_writev.
 * If success → we have write access and can proceed with full injection.
 *
 * Returns 0 if permitted, errno otherwise.
 */
JNIEXPORT jint JNICALL
Java_com_fdavids77_privilegekit_injector_DexInjector_nativeTestWrite(
        JNIEnv *env, jobject thiz, jint pid) {

    // Read the target's stack address from /proc/<pid>/maps
    char maps_path[64];
    snprintf(maps_path, sizeof(maps_path), "/proc/%d/maps", pid);

    FILE *f = fopen(maps_path, "r");
    if (!f) {
        LOGE("Cannot open %s: %s", maps_path, strerror(errno));
        return errno;
    }

    unsigned long stack_start = 0;
    char line[512];
    while (fgets(line, sizeof(line), f)) {
        if (strstr(line, "[stack]")) {
            sscanf(line, "%lx-", &stack_start);
            break;
        }
    }
    fclose(f);

    if (!stack_start) {
        LOGW("Could not find [stack] in /proc/%d/maps", pid);
        return ENOENT;
    }

    // Attempt to write 1 test byte
    char test_byte = 0x00;
    struct iovec local_iov  = { .iov_base = &test_byte, .iov_len = 1 };
    struct iovec remote_iov = { .iov_base = (void*)stack_start, .iov_len = 1 };

    ssize_t ret = process_vm_writev(pid, &local_iov, 1, &remote_iov, 1, 0);
    if (ret < 0) {
        int err = errno;
        LOGW("process_vm_writev test failed for PID %d: %s (errno=%d)",
             pid, strerror(err), err);
        return err;
    }

    LOGI("process_vm_writev permitted for PID %d", pid);
    return 0;
}

/**
 * Inject DEX bytes into the target process at targetAddr.
 *
 * This writes the DEX file into the target's anonymous memory region.
 * A companion DEX loader (written separately) must be triggered to
 * actually load the DEX — this function only handles the memory write.
 *
 * Full injection flow (TODO):
 * 1. Write DEX bytes to targetAddr (this function)
 * 2. Write a tiny bootstrap native hook that calls DexClassLoader
 * 3. Trigger the bootstrap via a thread's instruction pointer redirect
 *
 * Current implementation: write-only proof of concept.
 * The DEX loading trigger is the next research step.
 *
 * Returns 0 on success, errno on failure.
 */
JNIEXPORT jint JNICALL
Java_com_fdavids77_privilegekit_injector_DexInjector_nativeInject(
        JNIEnv *env, jobject thiz,
        jint pid, jlong target_addr,
        jbyteArray dex_bytes, jint dex_size) {

    jbyte *dex_data = (*env)->GetByteArrayElements(env, dex_bytes, NULL);
    if (!dex_data) {
        LOGE("Failed to get DEX byte array");
        return EINVAL;
    }

    LOGI("Writing %d DEX bytes to PID %d at 0x%lx", dex_size, pid, (unsigned long)target_addr);

    // Write in chunks (process_vm_writev has a limit per call)
    const size_t CHUNK_SIZE = 4096;
    size_t remaining = (size_t)dex_size;
    size_t offset = 0;
    int result = 0;

    while (remaining > 0) {
        size_t chunk = remaining < CHUNK_SIZE ? remaining : CHUNK_SIZE;

        struct iovec local_iov = {
            .iov_base = dex_data + offset,
            .iov_len  = chunk
        };
        struct iovec remote_iov = {
            .iov_base = (void*)(target_addr + offset),
            .iov_len  = chunk
        };

        ssize_t written = process_vm_writev(pid, &local_iov, 1, &remote_iov, 1, 0);
        if (written < 0) {
            result = errno;
            LOGE("process_vm_writev failed at offset %zu: %s (errno=%d)",
                 offset, strerror(result), result);
            break;
        }

        offset    += (size_t)written;
        remaining -= (size_t)written;
    }

    (*env)->ReleaseByteArrayElements(env, dex_bytes, dex_data, JNI_ABORT);

    if (result == 0) {
        LOGI("DEX write complete: %zu bytes written to PID %d", offset, pid);
    }

    return result;
}
