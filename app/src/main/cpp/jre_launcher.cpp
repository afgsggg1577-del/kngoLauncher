#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
#include <algorithm>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "kngoLauncherJRE"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::mutex g_windowMutex;
static ANativeWindow* g_window = nullptr;

typedef jint (JNICALL *JNI_CreateJavaVM_func)(JavaVM**, void**, void*);

static void appendCrashLog(const char* logPath, const char* level, const char* message) {
    if (logPath == nullptr || logPath[0] == '\0') {
        LOGE("[%s] %s", level, message);
        return;
    }
    FILE* f = fopen(logPath, "a");
    if (f != nullptr) {
        fprintf(f, "[%s] %s\n", level, message);
        fflush(f);
        fsync(fileno(f));
        fclose(f);
    }
    LOGE("[%s] %s", level, message);
}

static std::string jstringToStdString(JNIEnv* env, jstring jStr) {
    if (env == nullptr || jStr == nullptr) {
        return {};
    }
    const char* raw = env->GetStringUTFChars(jStr, nullptr);
    if (raw == nullptr) {
        return {};
    }
    std::string out(raw);
    env->ReleaseStringUTFChars(jStr, raw);
    return out;
}

static void safeDlclose(void*& handle) {
    if (handle != nullptr) {
        dlclose(handle);
        handle = nullptr;
    }
}

static void* safeDlopen(const char* path, const char* label, const char* logPath) {
    if (path == nullptr || path[0] == '\0') {
        std::string msg = std::string("dlopen skipped: empty path for ") + label;
        appendCrashLog(logPath, "JRE/ERROR", msg.c_str());
        return nullptr;
    }
    dlerror(); // Clear any prior error
    void* handle = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    const char* err = dlerror();
    if (handle == nullptr) {
        std::string msg = std::string("dlopen failed for ") + label +
            " (" + path + "): " + (err != nullptr ? err : "unknown dlerror");
        appendCrashLog(logPath, "JRE/ERROR", msg.c_str());
        return nullptr;
    }
    std::string okMsg = std::string("dlopen succeeded: ") + label + " (" + path + ")";
    appendCrashLog(logPath, "JRE/INFO", okMsg.c_str());
    return handle;
}

static void releaseNativeWindowLocked() {
    if (g_window != nullptr) {
        ANativeWindow_release(g_window);
        g_window = nullptr;
    }
}

extern "C" {

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM* /* vm */, void* /* reserved */) {
    std::lock_guard<std::mutex> lock(g_windowMutex);
    releaseNativeWindowLocked();
}

JNIEXPORT jint JNICALL
Java_com_example_engine_JvmBridge_nativeSetEnv(
    JNIEnv* env, jobject /* thiz */, jstring key, jstring value) {
    if (env == nullptr || key == nullptr || value == nullptr) {
        return -1;
    }
    const char* k = env->GetStringUTFChars(key, nullptr);
    const char* v = env->GetStringUTFChars(value, nullptr);
    int res = -1;
    if (k != nullptr && v != nullptr) {
        res = setenv(k, v, 1);
    }
    if (k != nullptr) env->ReleaseStringUTFChars(key, k);
    if (v != nullptr) env->ReleaseStringUTFChars(value, v);
    return res;
}

JNIEXPORT jint JNICALL
Java_com_example_engine_JvmBridge_nativeRedirectStdio(
    JNIEnv* env, jobject /* thiz */, jstring logFilePath) {
    if (env == nullptr || logFilePath == nullptr) {
        return -1;
    }
    const char* path = env->GetStringUTFChars(logFilePath, nullptr);
    if (path == nullptr) {
        return -1;
    }
    int fd = open(path, O_WRONLY | O_CREAT | O_APPEND, 0644);
    if (fd >= 0) {
        dup2(fd, STDOUT_FILENO);
        dup2(fd, STDERR_FILENO);
        close(fd);
    }
    env->ReleaseStringUTFChars(logFilePath, path);
    return fd >= 0 ? 0 : -1;
}

JNIEXPORT void JNICALL
Java_com_example_engine_JvmBridge_nativeCreateSurface(
    JNIEnv* env, jobject /* thiz */, jobject surface, jint width, jint height) {
    std::lock_guard<std::mutex> lock(g_windowMutex);
    releaseNativeWindowLocked();
    if (env == nullptr || surface == nullptr) {
        return;
    }
    g_window = ANativeWindow_fromSurface(env, surface);
    LOGI("Bound ANativeWindow %p (%dx%d) for GL4ES / LWJGL3", g_window, width, height);
}

JNIEXPORT void JNICALL
Java_com_example_engine_JvmBridge_nativeDestroySurface(
    JNIEnv* /* env */, jobject /* thiz */) {
    std::lock_guard<std::mutex> lock(g_windowMutex);
    releaseNativeWindowLocked();
}

JNIEXPORT void JNICALL
Java_com_example_engine_JvmBridge_nativeSendKeyEvent(
    JNIEnv* /* env */, jobject /* thiz */, jint glfwKeyCode, jboolean pressed) {
    LOGI("Key event code=%d pressed=%d", glfwKeyCode, pressed ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_com_example_engine_JvmBridge_nativeSendMouseEvent(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jfloat x,
    jfloat y,
    jint button,
    jboolean pressed,
    jboolean isRelative) {
    if (button >= 0) {
        LOGI("Mouse btn=%d pressed=%d at (%.1f, %.1f) rel=%d",
             button, pressed ? 1 : 0, x, y, isRelative ? 1 : 0);
    } else {
        (void) x;
        (void) y;
        (void) isRelative;
    }
}

/**
 * Safely loads libgl4es.so and libjvm.so via dlopen(), resolves JNI_CreateJavaVM,
 * starts the JVM inside the :game process, and logs any dlerror() or JNI error
 * directly into latestlog.txt without leaking handles or crashing on null refs.
 */
JNIEXPORT jint JNICALL
Java_com_example_engine_JvmBridge_nativeStartJvm(
    JNIEnv* env,
    jobject /* thiz */,
    jstring jvmLibPath,
    jstring gl4esLibPath,
    jstring logFilePath,
    jobjectArray jvmArgs,
    jstring classpath,
    jstring mainClass,
    jobjectArray gameArgs) {

    if (env == nullptr) {
        return -1;
    }

    const std::string logPath = jstringToStdString(env, logFilePath);
    const std::string gl4esPath = jstringToStdString(env, gl4esLibPath);
    const std::string jvmPath = jstringToStdString(env, jvmLibPath);
    const std::string cpStr = jstringToStdString(env, classpath);
    std::string classSlash = jstringToStdString(env, mainClass);

    if (classSlash.empty()) {
        appendCrashLog(logPath.c_str(), "JRE/ERROR", "Missing mainClass argument.");
        return -2;
    }
    std::replace(classSlash.begin(), classSlash.end(), '.', '/');

    // 1. Safely load GL4ES translation library
    void* gl4esHandle = safeDlopen(gl4esPath.c_str(), "libgl4es.so", logPath.c_str());
    if (gl4esHandle == nullptr) {
        return -10;
    }

    // 2. Safely load HotSpot libjvm.so
    void* jvmHandle = safeDlopen(jvmPath.c_str(), "libjvm.so", logPath.c_str());
    if (jvmHandle == nullptr) {
        safeDlclose(gl4esHandle);
        return -11;
    }

    // 3. Resolve JNI_CreateJavaVM with dlerror() check
    dlerror();
    auto createJavaVm = reinterpret_cast<JNI_CreateJavaVM_func>(
        dlsym(jvmHandle, "JNI_CreateJavaVM")
    );
    const char* symErr = dlerror();
    if (createJavaVm == nullptr) {
        std::string msg = std::string("dlsym(JNI_CreateJavaVM) failed: ") +
            (symErr != nullptr ? symErr : "symbol not found");
        appendCrashLog(logPath.c_str(), "JRE/ERROR", msg.c_str());
        safeDlclose(jvmHandle);
        safeDlclose(gl4esHandle);
        return -12;
    }

    // 4. Assemble JavaVMInitArgs safely
    std::vector<std::string> optionStrings;
    if (jvmArgs != nullptr) {
        const jsize jvmCount = env->GetArrayLength(jvmArgs);
        optionStrings.reserve(static_cast<size_t>(jvmCount) + 1);
        for (jsize i = 0; i < jvmCount; ++i) {
            auto item = static_cast<jstring>(env->GetObjectArrayElement(jvmArgs, i));
            if (item != nullptr) {
                std::string opt = jstringToStdString(env, item);
                if (!opt.empty()) {
                    optionStrings.emplace_back(std::move(opt));
                }
                env->DeleteLocalRef(item);
            }
        }
    }

    if (!cpStr.empty()) {
        optionStrings.emplace_back(std::string("-Djava.class.path=") + cpStr);
    }

    std::vector<JavaVMOption> vmOptions(optionStrings.size());
    for (size_t i = 0; i < optionStrings.size(); ++i) {
        vmOptions[i].optionString = const_cast<char*>(optionStrings[i].c_str());
        vmOptions[i].extraInfo = nullptr;
    }

    JavaVMInitArgs vmArgs{};
    vmArgs.version = JNI_VERSION_1_8;
    vmArgs.nOptions = static_cast<jint>(vmOptions.size());
    vmArgs.options = vmOptions.empty() ? nullptr : vmOptions.data();
    vmArgs.ignoreUnrecognized = JNI_TRUE;

    JavaVM* javaVm = nullptr;
    JNIEnv* jvmEnv = nullptr;
    jint createRes = createJavaVm(&javaVm, reinterpret_cast<void**>(&jvmEnv), &vmArgs);
    if (createRes != JNI_OK || jvmEnv == nullptr || javaVm == nullptr) {
        std::string msg = "JNI_CreateJavaVM failed with code " + std::to_string(createRes);
        appendCrashLog(logPath.c_str(), "JRE/ERROR", msg.c_str());
        safeDlclose(jvmHandle);
        safeDlclose(gl4esHandle);
        return -13;
    }
    appendCrashLog(logPath.c_str(), "JRE/INFO", "JNI_CreateJavaVM succeeded.");

    jint exitCode = 0;

    // 5. Locate Minecraft Main class & invoke main(String[] args)
    jclass mainCls = jvmEnv->FindClass(classSlash.c_str());
    if (mainCls == nullptr || jvmEnv->ExceptionCheck()) {
        if (jvmEnv->ExceptionCheck()) {
            jvmEnv->ExceptionDescribe();
            jvmEnv->ExceptionClear();
        }
        std::string msg = "FindClass failed for " + classSlash;
        appendCrashLog(logPath.c_str(), "JRE/ERROR", msg.c_str());
        exitCode = -14;
    }

    jmethodID mainMethod = nullptr;
    if (exitCode == 0) {
        mainMethod = jvmEnv->GetStaticMethodID(mainCls, "main", "([Ljava/lang/String;)V");
        if (mainMethod == nullptr || jvmEnv->ExceptionCheck()) {
            if (jvmEnv->ExceptionCheck()) {
                jvmEnv->ExceptionDescribe();
                jvmEnv->ExceptionClear();
            }
            appendCrashLog(logPath.c_str(), "JRE/ERROR", "GetStaticMethodID(main) failed.");
            exitCode = -15;
        }
    }

    jclass stringClass = nullptr;
    jobjectArray javaGameArgs = nullptr;
    if (exitCode == 0) {
        stringClass = jvmEnv->FindClass("java/lang/String");
        if (stringClass == nullptr || jvmEnv->ExceptionCheck()) {
            if (jvmEnv->ExceptionCheck()) {
                jvmEnv->ExceptionDescribe();
                jvmEnv->ExceptionClear();
            }
            appendCrashLog(logPath.c_str(), "JRE/ERROR", "FindClass(java/lang/String) failed.");
            exitCode = -17;
        }
    }

    if (exitCode == 0) {
        const jsize gameCount = (gameArgs != nullptr) ? env->GetArrayLength(gameArgs) : 0;
        javaGameArgs = jvmEnv->NewObjectArray(gameCount, stringClass, nullptr);
        if (javaGameArgs == nullptr || jvmEnv->ExceptionCheck()) {
            if (jvmEnv->ExceptionCheck()) {
                jvmEnv->ExceptionDescribe();
                jvmEnv->ExceptionClear();
            }
            appendCrashLog(logPath.c_str(), "JRE/ERROR", "NewObjectArray for gameArgs failed.");
            exitCode = -18;
        } else {
            for (jsize i = 0; i < gameCount; ++i) {
                auto item = static_cast<jstring>(env->GetObjectArrayElement(gameArgs, i));
                std::string argStr = jstringToStdString(env, item);
                if (item != nullptr) {
                    env->DeleteLocalRef(item);
                }
                jstring jArg = jvmEnv->NewStringUTF(argStr.c_str());
                if (jArg != nullptr) {
                    jvmEnv->SetObjectArrayElement(javaGameArgs, i, jArg);
                    jvmEnv->DeleteLocalRef(jArg);
                }
            }
        }
    }

    if (exitCode == 0) {
        jvmEnv->CallStaticVoidMethod(mainCls, mainMethod, javaGameArgs);
        if (jvmEnv->ExceptionCheck()) {
            jvmEnv->ExceptionDescribe();
            jvmEnv->ExceptionClear();
            appendCrashLog(logPath.c_str(), "JRE/ERROR", "Uncaught Java exception inside Minecraft main().");
            exitCode = -16;
        }
    }

    if (javaGameArgs != nullptr) jvmEnv->DeleteLocalRef(javaGameArgs);
    if (stringClass != nullptr) jvmEnv->DeleteLocalRef(stringClass);
    if (mainCls != nullptr) jvmEnv->DeleteLocalRef(mainCls);

    javaVm->DestroyJavaVM();
    safeDlclose(jvmHandle);
    safeDlclose(gl4esHandle);
    return exitCode;
}

} // extern "C"
