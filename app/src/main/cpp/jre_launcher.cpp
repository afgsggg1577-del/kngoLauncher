#include <jni.h>
#ifndef JNI_VERSION_1_8
#define JNI_VERSION_1_8 0x00010008
#endif
#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
#include <algorithm>
#include <atomic>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "kngoLauncherJRE"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::mutex g_windowMutex;
static ANativeWindow* g_window = nullptr;
static EGLDisplay g_eglDisplay = EGL_NO_DISPLAY;
static EGLSurface g_eglSurface = EGL_NO_SURFACE;
static EGLContext g_eglContext = EGL_NO_CONTEXT;
static EGLConfig g_eglConfig = nullptr;
static int g_surfaceWidth = 0;
static int g_surfaceHeight = 0;

static std::mutex g_vmMutex;
static JavaVM* g_activeJavaVm = nullptr;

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

static void* safeDlopen(const char* path, int flags, const char* label, const char* logPath) {
    if (path == nullptr || path[0] == '\0') {
        std::string msg = std::string("dlopen skipped: empty path for ") + label;
        appendCrashLog(logPath, "JRE/ERROR", msg.c_str());
        return nullptr;
    }
    dlerror();
    void* handle = dlopen(path, flags);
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

static bool fileReadable(const std::string& path) {
    return !path.empty() && access(path.c_str(), R_OK) == 0;
}

static void configureNativeEnvironment(
    const std::string& runtimeDir,
    const std::string& jreSubArch,
    const std::string& nativesDir,
    const std::string& gl4esLibName,
    const char* logPath
) {
    const std::string subArch = jreSubArch.empty() ? "aarch64" : jreSubArch;
    if (!runtimeDir.empty()) {
        setenv("JAVA_HOME", runtimeDir.c_str(), 1);
    }

    std::string ldLibraryPath;
    if (!nativesDir.empty()) {
        ldLibraryPath += nativesDir;
    }
    if (!runtimeDir.empty()) {
        auto appendDir = [&ldLibraryPath](const std::string& dir) {
            if (!ldLibraryPath.empty()) ldLibraryPath += ":";
            ldLibraryPath += dir;
        };
        appendDir(runtimeDir + "/lib/" + subArch);
        appendDir(runtimeDir + "/lib/" + subArch + "/server");
        appendDir(runtimeDir + "/lib/" + subArch + "/jli");
        appendDir(runtimeDir + "/lib");
        appendDir(runtimeDir + "/lib/server");
        appendDir(runtimeDir + "/lib/jli");
    }
    if (!ldLibraryPath.empty()) {
        setenv("LD_LIBRARY_PATH", ldLibraryPath.c_str(), 1);
    }

    // Configure GL4ES / OpenGL ES translation environment defaults before dlopen & JNI_CreateJavaVM
    setenv("LIBGL_ES", "2", 1);
    const char* existingMipmap = getenv("LIBGL_MIPMAP");
    setenv("LIBGL_MIPMAP", (existingMipmap != nullptr && existingMipmap[0] != '\0') ? existingMipmap : "3", 1);
    setenv("LIBGL_NORMALIZE", "1", 1);
    const std::string rendererLib = gl4esLibName.empty() ? "libgl4es_114.so" : gl4esLibName;
    setenv("ORG_LWJGL_OPENGL_LIBNAME", rendererLib.c_str(), 1);

    std::string envSummary = std::string("JAVA_HOME=") + (getenv("JAVA_HOME") ? getenv("JAVA_HOME") : "") +
        " | LIBGL_ES=" + (getenv("LIBGL_ES") ? getenv("LIBGL_ES") : "") +
        " | LIBGL_MIPMAP=" + (getenv("LIBGL_MIPMAP") ? getenv("LIBGL_MIPMAP") : "") +
        " | ORG_LWJGL_OPENGL_LIBNAME=" + rendererLib;
    appendCrashLog(logPath, "JRE/ENV", envSummary.c_str());
}

static void destroyEglResourcesLocked(bool terminateDisplay) {
    if (g_eglDisplay != EGL_NO_DISPLAY) {
        eglMakeCurrent(g_eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (g_eglSurface != EGL_NO_SURFACE) {
            eglDestroySurface(g_eglDisplay, g_eglSurface);
            g_eglSurface = EGL_NO_SURFACE;
        }
        if (g_eglContext != EGL_NO_CONTEXT) {
            eglDestroyContext(g_eglDisplay, g_eglContext);
            g_eglContext = EGL_NO_CONTEXT;
        }
        if (terminateDisplay) {
            eglTerminate(g_eglDisplay);
            g_eglDisplay = EGL_NO_DISPLAY;
            g_eglConfig = nullptr;
        }
    }
}

static void releaseNativeWindowLocked() {
    destroyEglResourcesLocked(true);
    if (g_window != nullptr) {
        ANativeWindow_release(g_window);
        g_window = nullptr;
    }
    g_surfaceWidth = 0;
    g_surfaceHeight = 0;
}

static bool initEglContextOnWindowLocked(ANativeWindow* window, jint width, jint height) {
    if (window == nullptr) return false;

    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display == EGL_NO_DISPLAY) {
        LOGE("eglGetDisplay failed: 0x%x", eglGetError());
        return false;
    }

    EGLint major = 0;
    EGLint minor = 0;
    if (!eglInitialize(display, &major, &minor)) {
        LOGE("eglInitialize failed: 0x%x", eglGetError());
        return false;
    }

    const EGLint configAttribs[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_DEPTH_SIZE, 16,
        EGL_NONE
    };

    EGLConfig config = nullptr;
    EGLint numConfigs = 0;
    if (!eglChooseConfig(display, configAttribs, &config, 1, &numConfigs) || numConfigs < 1) {
        LOGE("eglChooseConfig(GLES2) failed: 0x%x", eglGetError());
        eglTerminate(display);
        return false;
    }

    EGLint nativeFormat = 0;
    if (eglGetConfigAttrib(display, config, EGL_NATIVE_VISUAL_ID, &nativeFormat)) {
        ANativeWindow_setBuffersGeometry(window, width, height, nativeFormat);
    }

    EGLSurface eglSurface = eglCreateWindowSurface(display, config, window, nullptr);
    if (eglSurface == EGL_NO_SURFACE) {
        LOGE("eglCreateWindowSurface failed: 0x%x", eglGetError());
        eglTerminate(display);
        return false;
    }

    const EGLint ctxAttribs[] = {
        EGL_CONTEXT_CLIENT_VERSION, 2,
        EGL_NONE
    };
    EGLContext eglContext = eglCreateContext(display, config, EGL_NO_CONTEXT, ctxAttribs);
    if (eglContext == EGL_NO_CONTEXT) {
        LOGE("eglCreateContext(GLES2) failed: 0x%x", eglGetError());
        eglDestroySurface(display, eglSurface);
        eglTerminate(display);
        return false;
    }

    if (!eglMakeCurrent(display, eglSurface, eglSurface, eglContext)) {
        LOGE("eglMakeCurrent failed: 0x%x", eglGetError());
        eglDestroyContext(display, eglContext);
        eglDestroySurface(display, eglSurface);
        eglTerminate(display);
        return false;
    }

    glViewport(0, 0, width > 0 ? width : 1, height > 0 ? height : 1);
    glClearColor(0.067f, 0.075f, 0.082f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    eglSwapBuffers(display, eglSurface);

    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);

    g_eglDisplay = display;
    g_eglConfig = config;
    g_eglSurface = eglSurface;
    g_eglContext = eglContext;

    LOGI("Initialized EGL %d.%d GLES2 context for ANativeWindow %p (%dx%d)",
         major, minor, window, width, height);
    return true;
}

static void bindSurfaceInternal(JNIEnv* env, jobject surface, jint width, jint height) {
    std::lock_guard<std::mutex> lock(g_windowMutex);
    releaseNativeWindowLocked();
    if (env == nullptr || surface == nullptr) {
        return;
    }
    g_window = ANativeWindow_fromSurface(env, surface);
    if (g_window == nullptr) {
        LOGE("ANativeWindow_fromSurface returned nullptr");
        return;
    }
    ANativeWindow_acquire(g_window);
    g_surfaceWidth = width > 0 ? width : ANativeWindow_getWidth(g_window);
    g_surfaceHeight = height > 0 ? height : ANativeWindow_getHeight(g_window);
    ANativeWindow_release(g_window);

    initEglContextOnWindowLocked(g_window, g_surfaceWidth, g_surfaceHeight);
}

static JNIEnv* acquireActiveJvmEnv(bool& didAttach) {
    didAttach = false;
    std::lock_guard<std::mutex> lock(g_vmMutex);
    if (g_activeJavaVm == nullptr) {
        return nullptr;
    }
    JNIEnv* env = nullptr;
    jint status = g_activeJavaVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_8);
    if (status == JNI_OK && env != nullptr) {
        return env;
    }
    if (status == JNI_EDETACHED) {
        if (g_activeJavaVm->AttachCurrentThreadAsDaemon(&env, nullptr) == JNI_OK && env != nullptr) {
            didAttach = true;
            return env;
        }
    }
    return nullptr;
}

extern "C" {

/**
 * Exported symbol for LWJGL/GL4ES native bridges to retrieve the bound ANativeWindow*.
 */
JNIEXPORT ANativeWindow* kngo_get_native_window() {
    std::lock_guard<std::mutex> lock(g_windowMutex);
    return g_window;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM* /* vm */, void* /* reserved */) {
    {
        std::lock_guard<std::mutex> lock(g_vmMutex);
        g_activeJavaVm = nullptr;
    }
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
Java_com_example_engine_JvmBridge_nativeSetSurface(
    JNIEnv* env, jobject /* thiz */, jobject surface, jint width, jint height) {
    bindSurfaceInternal(env, surface, width, height);
}

JNIEXPORT void JNICALL
Java_com_example_engine_JvmBridge_nativeCreateSurface(
    JNIEnv* env, jobject /* thiz */, jobject surface, jint width, jint height) {
    bindSurfaceInternal(env, surface, width, height);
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
    bool didAttach = false;
    JNIEnv* jvmEnv = acquireActiveJvmEnv(didAttach);
    if (jvmEnv == nullptr) {
        return;
    }

    jclass bridgeCls = jvmEnv->FindClass("org/lwjgl/glfw/CallbackBridge");
    if (jvmEnv->ExceptionCheck()) {
        jvmEnv->ExceptionClear();
        bridgeCls = nullptr;
    }
    if (bridgeCls != nullptr) {
        jmethodID sendKeyMid = jvmEnv->GetStaticMethodID(bridgeCls, "nativeSendKey", "(IIIZ)V");
        if (jvmEnv->ExceptionCheck()) {
            jvmEnv->ExceptionClear();
            sendKeyMid = jvmEnv->GetStaticMethodID(bridgeCls, "receiveKeyEvent", "(IIZ)V");
            if (jvmEnv->ExceptionCheck()) {
                jvmEnv->ExceptionClear();
                sendKeyMid = nullptr;
            }
            if (sendKeyMid != nullptr) {
                jvmEnv->CallStaticVoidMethod(bridgeCls, sendKeyMid, glfwKeyCode, 0, pressed);
            }
        } else if (sendKeyMid != nullptr) {
            jvmEnv->CallStaticVoidMethod(bridgeCls, sendKeyMid, glfwKeyCode, 0, 1, pressed);
        }
        if (jvmEnv->ExceptionCheck()) {
            jvmEnv->ExceptionClear();
        }
        jvmEnv->DeleteLocalRef(bridgeCls);
    }

    if (didAttach && g_activeJavaVm != nullptr) {
        std::lock_guard<std::mutex> lock(g_vmMutex);
        if (g_activeJavaVm != nullptr) {
            g_activeJavaVm->DetachCurrentThread();
        }
    }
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
    bool didAttach = false;
    JNIEnv* jvmEnv = acquireActiveJvmEnv(didAttach);
    if (jvmEnv == nullptr) {
        return;
    }

    jclass bridgeCls = jvmEnv->FindClass("org/lwjgl/glfw/CallbackBridge");
    if (jvmEnv->ExceptionCheck()) {
        jvmEnv->ExceptionClear();
        bridgeCls = nullptr;
    }
    if (bridgeCls != nullptr) {
        if (button >= 0) {
            jmethodID mouseBtnMid = jvmEnv->GetStaticMethodID(bridgeCls, "nativeSendMouseButton", "(IZZ)Z");
            if (jvmEnv->ExceptionCheck()) {
                jvmEnv->ExceptionClear();
                mouseBtnMid = jvmEnv->GetStaticMethodID(bridgeCls, "mouseButtonCallback", "(IZ)V");
                if (jvmEnv->ExceptionCheck()) {
                    jvmEnv->ExceptionClear();
                    mouseBtnMid = nullptr;
                }
                if (mouseBtnMid != nullptr) {
                    jvmEnv->CallStaticVoidMethod(bridgeCls, mouseBtnMid, button, pressed);
                }
            } else if (mouseBtnMid != nullptr) {
                jvmEnv->CallStaticBooleanMethod(bridgeCls, mouseBtnMid, button, pressed, JNI_FALSE);
            }
        } else {
            jmethodID cursorMid = jvmEnv->GetStaticMethodID(bridgeCls, "nativeSendCursorPos", "(FF)Z");
            if (jvmEnv->ExceptionCheck()) {
                jvmEnv->ExceptionClear();
                cursorMid = jvmEnv->GetStaticMethodID(bridgeCls, "mousePosCallback", "(FF)V");
                if (jvmEnv->ExceptionCheck()) {
                    jvmEnv->ExceptionClear();
                    cursorMid = nullptr;
                }
                if (cursorMid != nullptr) {
                    jvmEnv->CallStaticVoidMethod(bridgeCls, cursorMid, x, y);
                }
            } else if (cursorMid != nullptr) {
                (void) isRelative;
                jvmEnv->CallStaticBooleanMethod(bridgeCls, cursorMid, x, y);
            }
        }
        if (jvmEnv->ExceptionCheck()) {
            jvmEnv->ExceptionClear();
        }
        jvmEnv->DeleteLocalRef(bridgeCls);
    }

    if (didAttach && g_activeJavaVm != nullptr) {
        std::lock_guard<std::mutex> lock(g_vmMutex);
        if (g_activeJavaVm != nullptr) {
            g_activeJavaVm->DetachCurrentThread();
        }
    }
}

JNIEXPORT jstring JNICALL
Java_com_example_engine_JvmBridge_nativeVerifyDlopen(
    JNIEnv* env, jobject /* thiz */, jstring libPath) {
    if (env == nullptr || libPath == nullptr) {
        return env != nullptr ? env->NewStringUTF("Invalid null library path") : nullptr;
    }
    const std::string path = jstringToStdString(env, libPath);
    if (path.empty()) {
        return env->NewStringUTF("Empty library path");
    }
    dlerror();
    void* handle = dlopen(path.c_str(), RTLD_LAZY | RTLD_LOCAL);
    const char* err = dlerror();
    if (handle == nullptr) {
        const char* msg = (err != nullptr) ? err : "unknown dlopen failure";
        LOGE("nativeVerifyDlopen failed for %s: %s", path.c_str(), msg);
        return env->NewStringUTF(msg);
    }
    dlclose(handle);
    return nullptr;
}

/**
 * Configures JAVA_HOME, LD_LIBRARY_PATH, LIBGL_ES=2, LIBGL_MIPMAP=3, LIBGL_NORMALIZE=1,
 * and ORG_LWJGL_OPENGL_LIBNAME via setenv(); loads libgl4es_114.so, libopenal.so,
 * liblwjgl.so, liblwjgl_opengl.so, liblwjgl_stb.so, libawt_xawt.so, libjli.so, and
 * libjvm.so in strict dependency order; releases the temporary precheck EGLSurface so
 * LWJGL owns the ANativeWindow; invokes JNI_CreateJavaVM; and runs Minecraft's main().
 */
JNIEXPORT jint JNICALL
Java_com_example_engine_JvmBridge_nativeStartJvm(
    JNIEnv* env,
    jobject /* thiz */,
    jstring jvmLibPath,
    jstring jliLibPath,
    jstring runtimeDirPath,
    jstring jreSubArch,
    jstring gl4esLibPath,
    jstring gl4esLibName,
    jstring nativesDirPath,
    jstring logFilePath,
    jobjectArray jvmArgs,
    jstring classpath,
    jstring mainClass,
    jobjectArray gameArgs) {

    if (env == nullptr) {
        return -1;
    }

    const std::string logPath = jstringToStdString(env, logFilePath);
    const std::string runtimeDir = jstringToStdString(env, runtimeDirPath);
    const std::string subArch = jstringToStdString(env, jreSubArch);
    const std::string gl4esPath = jstringToStdString(env, gl4esLibPath);
    const std::string rendererName = jstringToStdString(env, gl4esLibName);
    const std::string jvmPath = jstringToStdString(env, jvmLibPath);
    const std::string jliPath = jstringToStdString(env, jliLibPath);
    const std::string nativesDir = jstringToStdString(env, nativesDirPath);
    const std::string cpStr = jstringToStdString(env, classpath);
    std::string classSlash = jstringToStdString(env, mainClass);

    if (classSlash.empty()) {
        appendCrashLog(logPath.c_str(), "JRE/ERROR", "Missing mainClass argument.");
        return -2;
    }
    if (cpStr.empty()) {
        appendCrashLog(logPath.c_str(), "JRE/ERROR", "Empty Java classpath; missing Minecraft client JAR or libraries.");
        return -3;
    }
    std::replace(classSlash.begin(), classSlash.end(), '.', '/');

    // Configure process environment variables before loading JRE & GL4ES/LWJGL libraries
    configureNativeEnvironment(runtimeDir, subArch, nativesDir, rendererName, logPath.c_str());

    // Release temporary EGL check surface/context so LWJGL/GL4ES can own the ANativeWindow cleanly
    {
        std::lock_guard<std::mutex> lock(g_windowMutex);
        destroyEglResourcesLocked(true);
    }

    // 1. Load libgl4es_114.so
    void* gl4esHandle = safeDlopen(gl4esPath.c_str(), RTLD_NOW | RTLD_GLOBAL, "libgl4es_114.so", logPath.c_str());
    if (gl4esHandle == nullptr) {
        return -10;
    }

    // 2. Load libopenal.so -> liblwjgl.so -> liblwjgl_opengl.so -> liblwjgl_stb.so -> libawt_xawt.so in dependency order
    void* openalHandle = nullptr;
    void* lwjglHandle = nullptr;
    void* lwjglOpenglHandle = nullptr;
    void* lwjglStbHandle = nullptr;
    void* awtXawtHandle = nullptr;

    if (!nativesDir.empty()) {
        const std::string openalPath = nativesDir + "/libopenal.so";
        if (fileReadable(openalPath)) {
            openalHandle = safeDlopen(openalPath.c_str(), RTLD_NOW | RTLD_GLOBAL, "libopenal.so", logPath.c_str());
            if (openalHandle == nullptr) {
                safeDlclose(gl4esHandle);
                return -19;
            }
        }
        const std::string lwjglPath = nativesDir + "/liblwjgl.so";
        if (fileReadable(lwjglPath)) {
            lwjglHandle = safeDlopen(lwjglPath.c_str(), RTLD_LAZY | RTLD_GLOBAL, "liblwjgl.so", logPath.c_str());
            if (lwjglHandle == nullptr) {
                safeDlclose(openalHandle);
                safeDlclose(gl4esHandle);
                return -19;
            }
        }
        const std::string lwjglGlPath = nativesDir + "/liblwjgl_opengl.so";
        if (fileReadable(lwjglGlPath)) {
            lwjglOpenglHandle = safeDlopen(lwjglGlPath.c_str(), RTLD_LAZY | RTLD_GLOBAL, "liblwjgl_opengl.so", logPath.c_str());
            if (lwjglOpenglHandle == nullptr) {
                safeDlclose(lwjglHandle);
                safeDlclose(openalHandle);
                safeDlclose(gl4esHandle);
                return -19;
            }
        }
        const std::string lwjglStbPath = nativesDir + "/liblwjgl_stb.so";
        if (fileReadable(lwjglStbPath)) {
            lwjglStbHandle = safeDlopen(lwjglStbPath.c_str(), RTLD_LAZY | RTLD_GLOBAL, "liblwjgl_stb.so", logPath.c_str());
        }
        const std::string awtPath = nativesDir + "/libawt_xawt.so";
        if (fileReadable(awtPath)) {
            awtXawtHandle = safeDlopen(awtPath.c_str(), RTLD_LAZY | RTLD_GLOBAL, "libawt_xawt.so", logPath.c_str());
        }
    }

    // 3. Load libjli.so if present
    void* jliHandle = nullptr;
    if (fileReadable(jliPath)) {
        jliHandle = safeDlopen(jliPath.c_str(), RTLD_NOW | RTLD_GLOBAL, "libjli.so", logPath.c_str());
    }

    // 4. Load HotSpot libjvm.so
    void* jvmHandle = safeDlopen(jvmPath.c_str(), RTLD_NOW | RTLD_GLOBAL, "libjvm.so", logPath.c_str());
    if (jvmHandle == nullptr) {
        safeDlclose(jliHandle);
        safeDlclose(awtXawtHandle);
        safeDlclose(lwjglStbHandle);
        safeDlclose(lwjglOpenglHandle);
        safeDlclose(lwjglHandle);
        safeDlclose(openalHandle);
        safeDlclose(gl4esHandle);
        return -11;
    }

    // 5. Resolve JNI_CreateJavaVM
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
        safeDlclose(jliHandle);
        safeDlclose(awtXawtHandle);
        safeDlclose(lwjglStbHandle);
        safeDlclose(lwjglOpenglHandle);
        safeDlclose(lwjglHandle);
        safeDlclose(openalHandle);
        safeDlclose(gl4esHandle);
        return -12;
    }

    // 6. Assemble JavaVMInitArgs safely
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
    optionStrings.emplace_back(std::string("-Djava.class.path=") + cpStr);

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
        safeDlclose(jliHandle);
        safeDlclose(awtXawtHandle);
        safeDlclose(lwjglStbHandle);
        safeDlclose(lwjglOpenglHandle);
        safeDlclose(lwjglHandle);
        safeDlclose(openalHandle);
        safeDlclose(gl4esHandle);
        return -13;
    }

    {
        std::lock_guard<std::mutex> lock(g_vmMutex);
        g_activeJavaVm = javaVm;
    }
    appendCrashLog(logPath.c_str(), "JRE/INFO", "JNI_CreateJavaVM succeeded.");

    jint exitCode = 0;

    // 7. Locate Minecraft Main class & invoke main(String[] args)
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
                if (jvmEnv->ExceptionCheck()) {
                    jvmEnv->ExceptionClear();
                } else if (jArg != nullptr) {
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

    {
        std::lock_guard<std::mutex> lock(g_vmMutex);
        g_activeJavaVm = nullptr;
    }

    if (javaGameArgs != nullptr) jvmEnv->DeleteLocalRef(javaGameArgs);
    if (stringClass != nullptr) jvmEnv->DeleteLocalRef(stringClass);
    if (mainCls != nullptr) jvmEnv->DeleteLocalRef(mainCls);

    javaVm->DestroyJavaVM();
    safeDlclose(jvmHandle);
    safeDlclose(jliHandle);
    safeDlclose(awtXawtHandle);
    safeDlclose(lwjglStbHandle);
    safeDlclose(lwjglOpenglHandle);
    safeDlclose(lwjglHandle);
    safeDlclose(openalHandle);
    safeDlclose(gl4esHandle);
    return exitCode;
}

} // extern "C"
