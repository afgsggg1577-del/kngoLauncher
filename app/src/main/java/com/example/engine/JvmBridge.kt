package com.example.engine

import android.content.Context
import android.view.Surface
import com.example.data.model.AccountModel
import com.example.data.model.JvmRuntime
import com.example.data.model.LauncherSettings
import com.example.data.model.VersionDetail
import java.io.File

/**
 * JNI Bridge connecting Android's :game process to native HotSpot JVM & GL4ES/LWJGL:
 *  1. Verify JRE, libjvm.so, libgl4es_114.so, liblwjgl.so, liblwjgl_opengl.so, liblwjgl_stb.so,
 *     libopenal.so, and libawt_xawt.so
 *  2. Bind SurfaceView ANativeWindow & initialize EGL/GLES2 context via nativeSetSurface
 *  3. Export JAVA_HOME, LD_LIBRARY_PATH, LIBGL_ES, LIBGL_MIPMAP, LIBGL_NORMALIZE, and
 *     ORG_LWJGL_OPENGL_LIBNAME via setenv() in C++ & redirect stdio to latestlog.txt
 *  4. Safely dlopen() dependencies in strict order and invoke JNI_CreateJavaVM()
 */
object JvmBridge {

    private const val LATEST_LOG_NAME = "latestlog.txt"
    @Volatile
    private var nativeLibLoaded = false

    init {
        nativeLibLoaded = runCatching {
            System.loadLibrary("jre_launcher")
            true
        }.getOrElse {
            runCatching {
                System.loadLibrary("litecraft_jni")
                true
            }.getOrDefault(false)
        }
    }

    fun isNativeBridgeLoaded(): Boolean = nativeLibLoaded

    fun latestLogFile(context: Context): File =
        File(context.filesDir, LATEST_LOG_NAME)

    fun resetLatestLog(context: Context, header: String) {
        runCatching {
            latestLogFile(context).writeText(header.trimEnd() + "\n")
        }
    }

    fun appendLatestLog(context: Context, line: String) {
        runCatching {
            latestLogFile(context).appendText(line.trimEnd() + "\n")
        }
    }

    fun readLatestLog(context: Context): String {
        val file = latestLogFile(context)
        return if (file.exists()) {
            runCatching { file.readText() }.getOrDefault("Unable to read latestlog.txt")
        } else {
            "latestlog.txt has not been generated yet."
        }
    }

    external fun nativeSetEnv(key: String, value: String): Int
    external fun nativeRedirectStdio(logFilePath: String): Int
    external fun nativeSetSurface(surface: Surface?, width: Int, height: Int)
    external fun nativeCreateSurface(surface: Surface, width: Int, height: Int)
    external fun nativeDestroySurface()
    external fun nativeSendKeyEvent(glfwKeyCode: Int, pressed: Boolean)
    external fun nativeSendMouseEvent(
        x: Float,
        y: Float,
        button: Int,
        pressed: Boolean,
        isRelative: Boolean
    )

    external fun nativeVerifyDlopen(libPath: String): String?

    external fun nativeStartJvm(
        jvmLibPath: String,
        jliLibPath: String,
        runtimeDirPath: String,
        jreSubArch: String,
        gl4esLibPath: String,
        gl4esLibName: String,
        nativesDirPath: String,
        logFilePath: String,
        jvmArgs: Array<String>,
        classpath: String,
        mainClass: String,
        gameArgs: Array<String>
    ): Int

    fun safeVerifyDlopen(libPath: String): String? {
        if (!nativeLibLoaded) return null
        return runCatching { nativeVerifyDlopen(libPath) }.getOrNull()
    }

    fun safeSetEnv(key: String, value: String): Int {
        if (!nativeLibLoaded) return -1
        return runCatching { nativeSetEnv(key, value) }.getOrDefault(-1)
    }

    fun safeSetSurface(surface: Surface?, width: Int, height: Int) {
        if (!nativeLibLoaded) return
        if (surface == null || !surface.isValid) {
            runCatching { nativeSetSurface(null, 0, 0) }
            return
        }
        runCatching { nativeSetSurface(surface, width, height) }
    }

    fun safeCreateSurface(surface: Surface?, width: Int, height: Int) {
        safeSetSurface(surface, width, height)
    }

    fun safeDestroySurface() {
        if (!nativeLibLoaded) return
        runCatching { nativeDestroySurface() }
    }

    fun sendKeyEvent(glfwKeyCode: Int, isPressed: Boolean) {
        if (nativeLibLoaded) {
            runCatching { nativeSendKeyEvent(glfwKeyCode, isPressed) }
        }
    }

    fun sendMouseEvent(
        x: Float,
        y: Float,
        button: Int,
        isPressed: Boolean,
        isRelative: Boolean
    ) {
        if (nativeLibLoaded) {
            runCatching { nativeSendMouseEvent(x, y, button, isPressed, isRelative) }
        }
    }

    fun launchWithDiagnostics(
        context: Context,
        detail: VersionDetail,
        settings: LauncherSettings,
        account: AccountModel,
        runtime: JvmRuntime,
        surface: Surface?,
        width: Int,
        height: Int,
        resetLog: Boolean = true,
        libGlEsOverride: String? = null,
        lowEndGpuCompatMode: Boolean = false,
        onLog: (String) -> Unit
    ): Int {
        val runtimeManager = JavaRuntimeManager(context)
        val preflight = runtimeManager.verifyPreLaunchEnvironment(
            runtime = runtime,
            rendererLibName = settings.renderer.libName,
            jniLoaded = nativeLibLoaded
        )

        val spec = LaunchArgumentBuilder.buildLaunchCommand(
            context = context,
            detail = detail,
            settings = settings,
            account = account,
            runtime = runtime,
            windowWidth = width,
            windowHeight = height,
            libGlEsOverride = libGlEsOverride,
            lowEndGpuCompatMode = lowEndGpuCompatMode,
            is32Bit = preflight.is32BitDevice
        )

        fun logBoth(line: String) {
            appendLatestLog(context, line)
            onLog(line)
        }

        if (resetLog) {
            resetLatestLog(context, "=== kngoLauncher Launch Log (${detail.id}) ===")
        }
        logBoth("[kngoLauncher/CPU] Primary ABI: ${preflight.detectedPrimaryAbi} | Supported: ${preflight.supportedAbis.joinToString()} | 32-bit=${preflight.is32BitDevice}")
        logBoth("[kngoLauncher/Engine] Target MC: ${detail.id} (${detail.type}) | Runtime: ${runtime.displayName}")
        logBoth("[kngoLauncher/Engine] Renderer: ${settings.renderer.label} | LIBGL_ES=${spec.environment["LIBGL_ES"]} | ${width}x${height} | CompatFallback=$lowEndGpuCompatMode")
        logBoth("[kngoLauncher/Engine] MainClass: ${spec.mainClass}")
        logBoth("[kngoLauncher/Engine] GameDir: ${VersionInstaller.resolveMinecraftDir(context).absolutePath}")

        if (!preflight.isReady) {
            logBoth("[kngoLauncher/PREFLIGHT] Cannot start JVM — missing required native binaries/JRE:")
            preflight.missingItems.forEach { missing ->
                logBoth("[kngoLauncher/MISSING] $missing")
            }
            return -1
        }

        val mcDir = VersionInstaller.resolveMinecraftDir(context)
        val clientJar = File(mcDir, "versions/${detail.id}/${detail.id}.jar")
        if (!clientJar.exists() || clientJar.length() == 0L || spec.classpath.isBlank()) {
            logBoth("[kngoLauncher/MISSING] Client JAR or Maven classpath missing: ${clientJar.absolutePath}")
            return -3
        }

        val jvmLib = preflight.jvmLibFile ?: run {
            logBoth("[kngoLauncher/PREFLIGHT] Missing libjvm.so after preflight.")
            return -1
        }
        val gl4esLib = preflight.gl4esLibFile ?: run {
            logBoth("[kngoLauncher/PREFLIGHT] Missing renderer library ${settings.renderer.libName}.")
            return -1
        }
        val jliLibPath = runtimeManager.findJliLibrary(runtime)?.absolutePath.orEmpty()
        val logFile = latestLogFile(context).absolutePath

        spec.environment.forEach { (k, v) -> safeSetEnv(k, v) }
        val stdioRes = runCatching { nativeRedirectStdio(logFile) }.getOrElse { err ->
            logBoth("[kngoLauncher/JNI] nativeRedirectStdio failed: ${err.message}")
            -1
        }
        if (stdioRes != 0) {
            logBoth("[kngoLauncher/JNI] Warning: stdio redirection returned $stdioRes")
        }
        safeSetSurface(surface, width, height)

        val exitCode = try {
            nativeStartJvm(
                jvmLibPath = jvmLib.absolutePath,
                jliLibPath = jliLibPath,
                runtimeDirPath = preflight.expectedRuntimeDir.absolutePath,
                jreSubArch = runtimeManager.jreSubArchFolder(),
                gl4esLibPath = gl4esLib.absolutePath,
                gl4esLibName = settings.renderer.libName,
                nativesDirPath = preflight.expectedNativesDir.absolutePath,
                logFilePath = logFile,
                jvmArgs = spec.jvmFlags.toTypedArray(),
                classpath = spec.classpath,
                mainClass = spec.mainClass,
                gameArgs = spec.gameArgs.toTypedArray()
            )
        } catch (t: Throwable) {
            logBoth("[kngoLauncher/JNI] UnsatisfiedLinkError/native failure: ${t::class.java.simpleName}: ${t.message}")
            -99
        }
        if (exitCode != 0) {
            logBoth("[kngoLauncher/JNI] nativeStartJvm exited with code $exitCode. Check latestlog.txt for dlerror()/JNI diagnostics.")
        }
        return exitCode
    }
}
