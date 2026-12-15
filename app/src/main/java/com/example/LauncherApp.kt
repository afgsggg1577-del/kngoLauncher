package com.example

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Process
import com.example.data.prefs.LauncherPreferences
import com.example.engine.JvmBridge
import com.squareup.moshi.Moshi
import okhttp3.Cache
import okhttp3.OkHttpClient
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Global Application subclass for kngoLauncher v2.0.
 * - Preserves <50MB idle launcher RAM via lazy initialization & isolated `:game` process guard.
 * - Installs a global `Thread.setDefaultUncaughtExceptionHandler` that classifies failures into
 *   structured Error Codes (`ERR-101`..`ERR-999`), persists `last_crash.json`, and displays
 *   `ErrorDialogManager` immediately or on next `MainActivity` resume.
 */
class LauncherApp : Application() {

    val preferences: LauncherPreferences by lazy {
        LauncherPreferences(applicationContext)
    }

    val moshi: Moshi by lazy {
        Moshi.Builder().build()
    }

    val okHttpClient: OkHttpClient by lazy {
        val cacheDir = File(cacheDir, "http_manifest_cache")
        OkHttpClient.Builder()
            .cache(Cache(cacheDir, 4L * 1024L * 1024L)) // 4 MB disk cache
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var resumedActivityRef: WeakReference<Activity?> = WeakReference(null)
    private val handlingCrash = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        registerForegroundTracker()
        installGlobalCrashHandler()

        if (!isGameProcess()) {
            // Clamp initial RAM recommendation on first run based on physical RAM (2GB-4GB optimization)
            preferences.ensureDefaultRamForDevice(getTotalDeviceRamMb())
        }
    }

    private fun registerForegroundTracker() {
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) {
                resumedActivityRef = WeakReference(activity)
            }

            override fun onActivityPaused(activity: Activity) {
                if (resumedActivityRef.get() === activity) {
                    resumedActivityRef = WeakReference(null)
                }
            }

            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun installGlobalCrashHandler() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (!handlingCrash.compareAndSet(false, true)) {
                previousHandler?.uncaughtException(thread, throwable)
                return@setDefaultUncaughtExceptionHandler
            }

            val errorCode = classifyThrowable(throwable)
            val processTag = if (isGameProcess()) ":game" else ":launcher"

            if (isGameProcess()) {
                runCatching {
                    JvmBridge.appendLatestLog(
                        applicationContext,
                        "[UncaughtException/${errorCode.code}] Thread=${thread.name}: ${throwable::class.java.name}: ${throwable.message}"
                    )
                }
            }

            val activeActivity = resumedActivityRef.get()
            val isMainThread = thread == Looper.getMainLooper().thread
            val canShowInline = !isMainThread &&
                !isGameProcess() &&
                activeActivity != null &&
                !activeActivity.isFinishing &&
                !activeActivity.isDestroyed

            if (canShowInline) {
                ErrorDialogManager.showError(
                    context = activeActivity,
                    errorCode = errorCode,
                    title = "${errorCode.defaultTitle} (${thread.name})",
                    throwableOrMessage = throwable
                )
                handlingCrash.set(false)
                return@setDefaultUncaughtExceptionHandler
            }

            // Persist cross-process / restart crash record before terminating
            ErrorDialogManager.saveCrashReport(
                context = applicationContext,
                errorCode = errorCode,
                title = errorCode.defaultTitle,
                throwableOrMessage = throwable,
                processName = processTag
            )

            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable)
            } else {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
    }

    fun getTotalDeviceRamMb(): Int {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 2048
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        return (memInfo.totalMem / (1024L * 1024L)).toInt().coerceAtLeast(1024)
    }

    fun isGameProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            runCatching {
                File("/proc/self/cmdline").readText()
                    .trim('\u0000', ' ', '\n', '\r')
            }.getOrDefault("")
        }
        return processName.endsWith(":game")
    }

    companion object {
        fun classifyThrowable(throwable: Throwable?): ErrorCode {
            if (throwable == null) return ErrorCode.ERR_999
            if (throwable is LauncherModuleException) return throwable.errorCode

            val cause = generateSequence(throwable) { it.cause }
                .firstOrNull { it is LauncherModuleException } as? LauncherModuleException
            if (cause != null) return cause.errorCode

            val traceSummary = buildString {
                var cur: Throwable? = throwable
                var depth = 0
                while (cur != null && depth < 6) {
                    append(cur::class.java.name).append(' ').append(cur.message.orEmpty()).append('\n')
                    cur = cur.cause
                    depth++
                }
            }.lowercase()

            return when {
                traceSummary.contains("fabric") ||
                    traceSummary.contains("forge") ||
                    traceSummary.contains("modrinth") ||
                    traceSummary.contains("modloader") ||
                    traceSummary.contains("install_profile") ||
                    traceSummary.contains("inheritsfrom") ||
                    traceSummary.contains(".jar.disabled") ||
                    traceSummary.contains("err-501") -> ErrorCode.ERR_501

                traceSummary.contains("wine") ||
                    traceSummary.contains("box64") ||
                    traceSummary.contains("virtual_win_env") ||
                    traceSummary.contains("javaw.exe") ||
                    traceSummary.contains("err-601") -> ErrorCode.ERR_601

                traceSummary.contains("gl4es") ||
                    traceSummary.contains("libgl") ||
                    traceSummary.contains("opengl") ||
                    traceSummary.contains("egl") -> ErrorCode.ERR_402

                throwable is UnsatisfiedLinkError ||
                    traceSummary.contains("unsatisfiedlinkerror") ||
                    traceSummary.contains("dlopen") ||
                    traceSummary.contains("libjvm") ||
                    traceSummary.contains("libjre_launcher") ||
                    traceSummary.contains("liblitecraft_jni") ||
                    traceSummary.contains("jni") -> ErrorCode.ERR_401

                traceSummary.contains("xbox") ||
                    traceSummary.contains("xsts") ||
                    traceSummary.contains("microsoft") ||
                    traceSummary.contains("oauth") ||
                    traceSummary.contains("devicecode") -> ErrorCode.ERR_301

                traceSummary.contains("32-bit") ||
                    traceSummary.contains("unsupported 32") ||
                    traceSummary.contains("abi") -> ErrorCode.ERR_202

                traceSummary.contains(".tar.xz") ||
                    traceSummary.contains("tararchive") ||
                    traceSummary.contains("xzinputstream") ||
                    traceSummary.contains("pojav") ||
                    traceSummary.contains("jre") -> ErrorCode.ERR_201

                traceSummary.contains("sha-1") ||
                    traceSummary.contains("sha1") ||
                    traceSummary.contains("assetdownloader") -> ErrorCode.ERR_102

                traceSummary.contains("version_manifest") ||
                    traceSummary.contains("mojang") ||
                    traceSummary.contains("unknownhost") ||
                    traceSummary.contains("sockettimeout") ||
                    traceSummary.contains("connectexception") -> ErrorCode.ERR_101

                else -> ErrorCode.ERR_999
            }
        }
    }
}
