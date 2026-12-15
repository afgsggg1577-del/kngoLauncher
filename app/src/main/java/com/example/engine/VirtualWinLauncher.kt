package com.example.engine

import android.content.Context
import com.example.ErrorCode
import com.example.LauncherModuleException
import com.example.data.model.AccountModel
import com.example.data.model.JvmRuntime
import com.example.data.model.LauncherSettings
import com.example.data.model.RendererBackend
import com.example.data.model.VersionDetail
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

data class VirtualWinCommandSpec(
    val command: List<String>,
    val environment: Map<String, String>,
    val workingDir: File
) {
    fun formatPreview(): String = command.joinToString(" ")
}

/**
 * Headless Virtual Windows Process Launcher (**Mojo Style**):
 * Executes Windows OpenJDK (`javaw.exe`) directly through stripped Wine + Box64
 * without launching any desktop window manager or explorer shell.
 */
object VirtualWinLauncher {

    fun toWinePath(unixPath: String): String {
        val clean = unixPath.trim()
        if (clean.isEmpty()) return clean
        if (clean.length >= 2 && clean[1] == ':') return clean
        val normalized = clean.replace('/', '\\')
        return if (normalized.startsWith("\\")) "Z:$normalized" else "Z:\\$normalized"
    }

    fun buildHeadlessEnvironment(
        envStatus: VirtualWinEnvStatus,
        settings: LauncherSettings,
        nativesDir: File
    ): Map<String, String> {
        val root = envStatus.rootDir
        val libPaths = listOf(
            File(root, "lib").absolutePath,
            File(root, "lib64").absolutePath,
            File(root, "wine/lib").absolutePath,
            File(root, "wine/lib64").absolutePath,
            File(root, "wine/lib/wine/x86_64-unix").absolutePath,
            nativesDir.absolutePath
        ).distinct().joinToString(":")

        val useZink = settings.renderer == RendererBackend.ZINK
        val useLowMemGl = settings.isUltraLowEndModeEnabled
        val glesVersion = if (useLowMemGl) "2" else settings.renderer.glesVersion

        return linkedMapOf<String, String>().apply {
            put("HOME", root.absolutePath)
            put("WINEPREFIX", envStatus.winePrefixDir.absolutePath)
            put("WINEARCH", "win64")
            put("WINEDEBUG", "-all")
            put("WINEDLLOVERRIDES", "mscoree,mshtml=")
            put("WINEESYNC", "1")
            put("DISPLAY", ":0")
            put("TERM", "xterm")

            // Box64 DynaRec optimizations for ARM64 execution
            put("BOX64_DYNAREC", "1")
            put("BOX64_NOBANNER", "1")
            put("BOX64_LOG", "0")
            put("BOX64_DYNAREC_FASTNAN", "1")
            put("BOX64_DYNAREC_STRONGMEM", "0")
            put("BOX64_LD_LIBRARY_PATH", libPaths)
            put("LD_LIBRARY_PATH", libPaths)

            // OpenGL / GLES / Zink graphics translation
            put("LIBGL_ES", glesVersion)
            put("LIBGL_MIPMAP", if (useLowMemGl) "0" else "3")
            put("LIBGL_NORMALIZE", "1")
            put("ORG_LWJGL_OPENGL_LIBNAME", settings.renderer.libName)
            put("MESA_GL_VERSION_OVERRIDE", if (useLowMemGl) "2.1" else "4.3")
            if (useZink) {
                put("GALLIUM_DRIVER", "zink")
                put("MESA_LOADER_DRIVER_OVERRIDE", "zink")
            }
            if (useLowMemGl) {
                put("LIBGL_NOERROR", "1")
                put("LIBGL_SHRINK", "1")
            }
        }
    }

    fun buildWindowsCommand(
        context: Context,
        envStatus: VirtualWinEnvStatus,
        detail: VersionDetail,
        settings: LauncherSettings,
        account: AccountModel,
        runtime: JvmRuntime,
        windowWidth: Int = 1280,
        windowHeight: Int = 720
    ): VirtualWinCommandSpec {
        val wineBin = envStatus.wineBinary
            ?: throw LauncherModuleException(
                errorCode = ErrorCode.ERR_601,
                message = "Wine binary missing in ${envStatus.rootDir.absolutePath}"
            )
        val javaExe = envStatus.windowsJavaExe
            ?: throw LauncherModuleException(
                errorCode = ErrorCode.ERR_601,
                message = "Windows javaw.exe missing in ${envStatus.rootDir.absolutePath}"
            )

        val mcDir = VersionInstaller.resolveMinecraftDir(context)
        val nativesDir = JavaRuntimeManager(context).nativesDir(envStatus.abiFolder)
        val effective = LaunchArgumentBuilder.resolveEffectiveDetail(context, detail)

        runCatching {
            OfflineSkinManager.prepareSkinPackForLaunch(
                context = context,
                minecraftDir = mcDir,
                isOfflineAccount = !account.isMicrosoft
            )
        }

        val winNativesDir = listOf(
            File(envStatus.rootDir, "natives"),
            File(mcDir, "versions/${effective.id}/natives"),
            nativesDir
        ).firstOrNull { it.exists() } ?: nativesDir

        val baseJvmFlags = LaunchArgumentBuilder.buildJvmFlags(
            settings = settings,
            runtime = runtime,
            windowWidth = windowWidth,
            windowHeight = windowHeight,
            userHomePath = toWinePath(mcDir.absolutePath),
            is32Bit = false,
            nativesDirPath = toWinePath(winNativesDir.absolutePath)
        )
        val detailJvmFlags = LaunchArgumentBuilder.buildDetailJvmFlags(
            detail = effective,
            libraryDirPath = toWinePath(File(mcDir, "libraries").absolutePath),
            classpathSeparator = ";",
            nativesDirPath = toWinePath(winNativesDir.absolutePath)
        )
        val jvmFlags = (baseJvmFlags + detailJvmFlags).distinct()

        val unixClasspath = LaunchArgumentBuilder.buildClasspath(context, effective)
        val windowsClasspath = unixClasspath
            .split(File.pathSeparator)
            .filter { it.isNotBlank() }
            .joinToString(";") { toWinePath(it) }

        val gameArgs = LaunchArgumentBuilder.buildGameArguments(
            gameDir = mcDir,
            assetsDir = File(mcDir, "assets"),
            detail = effective,
            account = account
        ).map { arg ->
            if (arg.startsWith(mcDir.absolutePath)) toWinePath(arg) else arg
        }

        val cmd = buildList {
            if (envStatus.requiresBox64) {
                val box64 = envStatus.box64Binary
                    ?: throw LauncherModuleException(
                        errorCode = ErrorCode.ERR_601,
                        message = "Box64 binary missing for ARM64 in ${envStatus.rootDir.absolutePath}"
                    )
                add(box64.absolutePath)
            }
            add(wineBin.absolutePath)
            add(toWinePath(javaExe.absolutePath))
            addAll(jvmFlags)
            if (windowsClasspath.isNotBlank()) {
                add("-cp")
                add(windowsClasspath)
            }
            add(effective.mainClass)
            addAll(gameArgs)
        }

        return VirtualWinCommandSpec(
            command = cmd,
            environment = buildHeadlessEnvironment(envStatus, settings, nativesDir),
            workingDir = mcDir
        )
    }

    /**
     * Launches Windows `javaw.exe` inside headless Wine (+ Box64 on ARM64), streaming
     * stdout/stderr to `latestlog.txt` and [onLog], and throws [LauncherModuleException]
     * (`ERR_601`) on startup failure or non-zero exit code.
     */
    fun launch(
        context: Context,
        detail: VersionDetail,
        settings: LauncherSettings,
        account: AccountModel,
        runtime: JvmRuntime,
        windowWidth: Int = 1280,
        windowHeight: Int = 720,
        onProcessStarted: ((Process) -> Unit)? = null,
        onLog: ((String) -> Unit)? = null
    ): Int {
        fun emit(line: String) {
            JvmBridge.appendLatestLog(context, line)
            onLog?.invoke(line)
        }

        val envManager = VirtualWinEnvManager(context)
        val status = envManager.inspectStatus()
        if (!status.isReady) {
            val report = status.formatReport()
            emit("[VirtualWinEnv/${ErrorCode.ERR_601.code}] Environment not ready:\n$report")
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_601,
                message = "Virtual Windows Environment is not installed or incomplete:\n$report"
            )
        }

        envManager.prepareHeadlessWinePrefix(status.rootDir, status.winePrefixDir)

        val spec = buildWindowsCommand(
            context = context,
            envStatus = status,
            detail = detail,
            settings = settings,
            account = account,
            runtime = runtime,
            windowWidth = windowWidth,
            windowHeight = windowHeight
        )

        emit("[VirtualWinEnv] Headless Mojo-style backend active (${status.abiFolder})")
        emit("[VirtualWinEnv] WINEPREFIX=${spec.environment["WINEPREFIX"]} WINEDEBUG=${spec.environment["WINEDEBUG"]} BOX64_DYNAREC=${spec.environment["BOX64_DYNAREC"]}")
        emit("[VirtualWinEnv] GL=${spec.environment["LIBGL_ES"]} GALLIUM_DRIVER=${spec.environment["GALLIUM_DRIVER"] ?: "gl4es"}")
        emit("[VirtualWinEnv] Launching ${spec.command.take(3).joinToString(" ")} -> ${detail.mainClass}")

        val process = try {
            val pb = ProcessBuilder(spec.command)
                .directory(spec.workingDir)
                .redirectErrorStream(true)
            pb.environment().putAll(spec.environment)
            pb.start()
        } catch (t: Throwable) {
            emit("[VirtualWinEnv/${ErrorCode.ERR_601.code}] Process start failed: ${t.message}")
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_601,
                message = "Failed to start Wine/Box64 Windows Java process: ${t.message ?: t::class.java.simpleName}",
                cause = t
            )
        }

        onProcessStarted?.invoke(process)

        runCatching {
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    emit("[Wine/Java] $line")
                }
            }
        }

        val exitCode = process.waitFor()
        emit("[VirtualWinEnv] Windows Java process exited with code $exitCode")
        if (exitCode != 0) {
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_601,
                message = buildString {
                    appendLine("Virtual Windows Environment (Wine/Box64) exited with code $exitCode.")
                    appendLine("Target: Minecraft ${detail.id} on ${status.abiFolder}")
                    append("Check latestlog.txt for Wine, Box64, or Windows OpenJDK output.")
                }
            )
        }
        return exitCode
    }
}
