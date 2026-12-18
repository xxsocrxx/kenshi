



#include "BoxCore.h"
#include "Log.h"
#include "IO.h"
#include <jni.h>
#include <JniHook/JniHook.h>
#include <Hook/VMClassLoaderHook.h>
#include <Hook/UnixFileSystemHook.h>
#include <Hook/FileSystemHook.h>
#include <Hook/BinderHook.h>
#include <Hook/DexFileHook.h>
#include <Hook/RuntimeHook.h>
#include "Utils/HexDump.h"
#include "hidden_api.h"
#include "xdl.h"
#include "Dobby/dobby.h"
#include <atomic>
#include <dlfcn.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

struct {
    JavaVM *vm;
    jclass NativeCoreClass;
    jmethodID getCallingUidId;
    jmethodID redirectPathString;
    jmethodID redirectPathFile;
    jmethodID loadEmptyDex;
    jmethodID loadEmptyDexL;
    int api_level;
} VMEnv;


JNIEnv *getEnv() {
    JNIEnv *env;
    VMEnv.vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    return env;
}

JNIEnv *ensureEnvCreated() {
    JNIEnv *env = getEnv();
    if (env == NULL) {
        VMEnv.vm->AttachCurrentThread(&env, NULL);
    }
    return env;
}

int BoxCore::getCallingUid(JNIEnv *env, int orig) {
    env = ensureEnvCreated();
    return env->CallStaticIntMethod(VMEnv.NativeCoreClass, VMEnv.getCallingUidId, orig);
}

jstring BoxCore::redirectPathString(JNIEnv *env, jstring path) {
    env = ensureEnvCreated();
    return (jstring) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathString, path);
}

jobject BoxCore::redirectPathFile(JNIEnv *env, jobject path) {
    env = ensureEnvCreated();
    return env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathFile, path);
}

jlongArray BoxCore::loadEmptyDex(JNIEnv *env) {
    env = ensureEnvCreated();
    return (jlongArray) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.loadEmptyDex);
}

int BoxCore::getApiLevel() {
    return VMEnv.api_level;
}

JavaVM *BoxCore::getJavaVM() {
    return VMEnv.vm;
}

void nativeHook(JNIEnv *env) {
    BaseHook::init(env);
    UnixFileSystemHook::init(env);
    FileSystemHook::init();
    VMClassLoaderHook::init(env);

    BinderHook::init(env);
    DexFileHook::init(env);
}

void hideXposed(JNIEnv *env, jclass clazz) {
    ALOGD("set hideXposed");
    VMClassLoaderHook::hideXposed();
}

void init(JNIEnv *env, jobject clazz, jint api_level) {
    ALOGD("NativeCore init.");
    VMEnv.api_level = api_level;
    VMEnv.NativeCoreClass = (jclass) env->NewGlobalRef(env->FindClass(VMCORE_CLASS));
    VMEnv.getCallingUidId = env->GetStaticMethodID(VMEnv.NativeCoreClass, "getCallingUid", "(I)I");
    VMEnv.redirectPathString = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                      "(Ljava/lang/String;)Ljava/lang/String;");
    VMEnv.redirectPathFile = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                    "(Ljava/io/File;)Ljava/io/File;");
    VMEnv.loadEmptyDex = env->GetStaticMethodID(VMEnv.NativeCoreClass, "loadEmptyDex",
                                                "()[J");

    JniHook::InitJniHook(env, api_level);
}

void addIORule(JNIEnv *env, jclass clazz, jstring target_path,
               jstring relocate_path) {
    ALOGD("set addIORule");
    IO::addRule(env->GetStringUTFChars(target_path, JNI_FALSE),
                env->GetStringUTFChars(relocate_path, JNI_FALSE));
}

void enableIO(JNIEnv *env, jclass clazz) {
    ALOGD("set enableIO");
    IO::init(env);
    nativeHook(env);
}

bool disableHiddenApi(JNIEnv *env, jclass clazz) {
    ALOGD("set disableHiddenApi");
    if(!disable_hidden_api(env)){
        ALOGD("set disableHiddenApi Fail!!!");
        return false;
    }
    return true;
}

bool disableResourceLoading(JNIEnv *env, jclass clazz) {
    ALOGD("set disableResourceLoading");
    if(!disable_resource_loading()){
        ALOGD("set disableResourceLoading Fail!!!");
        return false;
    }
    return true;
}

typedef unsigned int (*eglSwapBuffers_t)(void *dpy, void *surface);
static eglSwapBuffers_t gOrigEglSwapBuffers = nullptr;
static std::atomic<bool> gFrameLimiterStarted{false};
static std::atomic<int> gTargetFps{0};
static std::atomic<int64_t> gFramesCount{0};
static std::atomic<int64_t> gLastSwapNs{0};

static int64_t monotonicNowNs() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000000000LL + (int64_t) ts.tv_nsec;
}

static unsigned int hookedEglSwapBuffers(void *dpy, void *surface) {
    int fps = gTargetFps.load(std::memory_order_relaxed);
    if (fps > 0 && fps <= 60) {
        int64_t intervalNs = 1000000000LL / (int64_t) fps;
        int64_t nowNs = monotonicNowNs();
        int64_t prevNs = gLastSwapNs.load(std::memory_order_relaxed);
        if (prevNs > 0) {
            int64_t elapsedNs = nowNs - prevNs;
            if (elapsedNs >= 0 && elapsedNs < intervalNs) {
                int64_t sleepUs = (intervalNs - elapsedNs) / 1000LL;
                if (sleepUs > 500 && sleepUs <= 1000000) {
                    usleep((useconds_t) sleepUs);
                }
            }
        }
        gLastSwapNs.store(monotonicNowNs(), std::memory_order_relaxed);
    }
    gFramesCount.fetch_add(1, std::memory_order_relaxed);
    if (gOrigEglSwapBuffers != nullptr) {
        return gOrigEglSwapBuffers(dpy, surface);
    }
    return 1;
}

jboolean startFrameLimiter(JNIEnv *env, jclass clazz) {
    if (gFrameLimiterStarted.load(std::memory_order_acquire)) {
        return JNI_TRUE;
    }
    void *handle = xdl_open("libEGL.so", XDL_DEFAULT);
    if (handle == nullptr) {
        handle = xdl_open("libEGL.so", XDL_TRY_FORCE_LOAD);
    }
    if (handle == nullptr) {
        return JNI_FALSE;
    }
    void *sym = xdl_sym(handle, "eglSwapBuffers", nullptr);
    if (sym == nullptr) {
        sym = xdl_dsym(handle, "eglSwapBuffers", nullptr);
    }
    if (sym == nullptr) {
        return JNI_FALSE;
    }
    void *orig = nullptr;
    if (DobbyHook(sym, (void *) hookedEglSwapBuffers, &orig) == 0 && orig != nullptr) {
        gOrigEglSwapBuffers = (eglSwapBuffers_t) orig;
        gFrameLimiterStarted.store(true, std::memory_order_release);
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

void setFrameLimit(JNIEnv *env, jclass clazz, jint fps) {
    int clamped = (int) fps;
    if (clamped < 0) clamped = 0;
    if (clamped > 60) clamped = 60;
    gTargetFps.store(clamped, std::memory_order_relaxed);
}

jlong frameLimiterFrames(JNIEnv *env, jclass clazz) {
    return (jlong) gFramesCount.load(std::memory_order_relaxed);
}

jstring frameLimiterStatus(JNIEnv *env, jclass clazz) {
    char buf[96];
    snprintf(buf, sizeof(buf), "started=%d,fps=%d,frames=%lld",
             gFrameLimiterStarted.load() ? 1 : 0,
             gTargetFps.load(),
             (long long) gFramesCount.load());
    return env->NewStringUTF(buf);
}

jlong pageOutAnon(JNIEnv *env, jclass clazz) {
    FILE *fp = fopen("/proc/self/maps", "r");
    if (fp == nullptr) return 0;
    long pageSize = sysconf(_SC_PAGESIZE);
    if (pageSize <= 0) pageSize = 4096;
    jlong totalAdvised = 0;
    char line[512];
    const int kMadvPageOut = 21;
    const int kMadvCold = 20;
    while (fgets(line, sizeof(line), fp) != nullptr) {
        unsigned long long start = 0;
        unsigned long long end = 0;
        char perms[8] = {0};
        unsigned long long offset = 0;
        char dev[16] = {0};
        unsigned long long inode = 0;
        int pathIdx = 0;
        if (sscanf(line, "%llx-%llx %7s %llx %15s %llu %n",
                   &start, &end, perms, &offset, dev, &inode, &pathIdx) < 6) {
            continue;
        }
        if (inode != 0) continue;
        if (perms[0] != 'r' || perms[1] != 'w' || perms[3] != 'p') continue;
        if (end <= start) continue;
        unsigned long long len = end - start;
        if (len < (unsigned long long) (pageSize * 16) || len > (256ULL * 1024ULL * 1024ULL)) {
            continue;
        }
        const char *path = (pathIdx > 0 && pathIdx < (int) sizeof(line)) ? (line + pathIdx) : "";
        if (strstr(path, "[stack") != nullptr || strstr(path, "[vvar]") != nullptr ||
            strstr(path, "[vdso]") != nullptr || strstr(path, "dalvik-LinearAlloc") != nullptr) {
            continue;
        }
        if (madvise((void *) (uintptr_t) start, (size_t) len, kMadvPageOut) == 0) {
            totalAdvised += (jlong) len;
        } else if (errno == EINVAL && madvise((void *) (uintptr_t) start, (size_t) len, kMadvCold) == 0) {
            totalAdvised += (jlong) len;
        }
    }
    fclose(fp);
    return totalAdvised;
}

jboolean trimNativeHeap(JNIEnv *env, jclass clazz) {
    typedef int (*mallopt_fn)(int param, int value);
    mallopt_fn fn = (mallopt_fn) dlsym(RTLD_DEFAULT, "mallopt");
    if (fn == nullptr) return JNI_FALSE;
    int r1 = fn(-101 /* M_PURGE */, 0);
    int r2 = fn(-102 /* M_PURGE_ALL */, 0);
    return (r1 == 1 || r2 == 1) ? JNI_TRUE : JNI_FALSE;
}

static JNINativeMethod gMethods[] = {
        {"disableHiddenApi", "()Z",                               (void *) disableHiddenApi},
        {"disableResourceLoading", "()Z",                         (void *) disableResourceLoading},
        {"hideXposed", "()V",                                     (void *) hideXposed},
        {"addIORule",  "(Ljava/lang/String;Ljava/lang/String;)V", (void *) addIORule},
        {"enableIO",   "()V",                                     (void *) enableIO},
        {"init",       "(I)V",                                    (void *) init},
        {"startFrameLimiter", "()Z",                              (void *) startFrameLimiter},
        {"setFrameLimit", "(I)V",                                 (void *) setFrameLimit},
        {"frameLimiterFrames", "()J",                             (void *) frameLimiterFrames},
        {"frameLimiterStatus", "()Ljava/lang/String;",            (void *) frameLimiterStatus},
        {"pageOutAnon", "()J",                                    (void *) pageOutAnon},
        {"trimNativeHeap", "()Z",                                 (void *) trimNativeHeap},
};

int registerNativeMethods(JNIEnv *env, const char *className,
                          JNINativeMethod *gMethods, int numMethods) {
    jclass clazz;
    clazz = env->FindClass(className);
    if (clazz == nullptr) {
        return JNI_FALSE;
    }
    if (env->RegisterNatives(clazz, gMethods, numMethods) < 0) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

int registerNatives(JNIEnv *env) {
    if (!registerNativeMethods(env, VMCORE_CLASS, gMethods,
                               sizeof(gMethods) / sizeof(gMethods[0])))
        return JNI_FALSE;
    return JNI_TRUE;
}

void registerMethod(JNIEnv *jenv) {
    registerNatives(jenv);
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    VMEnv.vm = vm;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_EVERSION;
    }
    registerMethod(env);
    return JNI_VERSION_1_6;
}