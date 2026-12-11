package com.example.engine

import android.content.Context
import com.example.data.model.AccountModel
import com.example.data.model.GcPreset
import com.example.data.model.JvmRuntime
import com.example.data.model.LauncherSettings
import com.example.data.model.VersionDetail
import java.io.File

data class LaunchCommandSpec(
    val runtime: JvmRuntime,
    val jvmFlags: List<String>,
    val classpath: String,
    val mainClass: String,
    val gameArgs: List<String>,
    val environment: Map<String, String>
) {
    fun toCommandString(javaExecutable: String = "java"): String {
        val parts = mutableListOf(javaExecutable)
        parts.addAll(jvmFlags)
        if (classpath.isNotBlank()) {
            parts.add("-cp")
            parts.add(classpath)
        }
        parts.add(mainClass)
        parts.addAll(gameArgs)
        return parts.joinToString(" ")
    }
}

/**
 * Dynamically builds the complete JVM launch flags, classpath, environment variables,
 * and Minecraft game arguments for low-end 2GB–4GB RAM Android devices.
 */
object LaunchArgumentBuilder {

    fun buildJvmFlags(
        settings: LauncherSettings,
        runtime: JvmRuntime,
        windowWidth: Int = 1280,
        windowHeight: Int = 720,
        userHomePath: String = "/data/user/0/kngolauncher",
        is32Bit: Boolean = false
    ): List<String> {
        val args = mutableListOf<String>()
        val requestedMaxMb = settings.allocatedRamMb.coerceIn(512, 2048)
        // 32-bit ART/JVM address space cannot safely reserve >1024MB contiguous Java heap
        val maxRamMb = if (is32Bit) requestedMaxMb.coerceAtMost(1024) else requestedMaxMb
        val minRamMb = (maxRamMb / 2).coerceAtLeast(256)

        args.add("-Xms${minRamMb}M")
        args.add("-Xmx${maxRamMb}M")
        if (is32Bit) {
            args.add("-Xss512k")
            args.add("-XX:ReservedCodeCacheSize=128M")
        }

        when (settings.gcPreset) {
            GcPreset.LOW_RAM_G1GC -> {
                args.add("-XX:+UseG1GC")
                args.add("-XX:MaxGCPauseMillis=50")
                args.add("-XX:G1HeapRegionSize=4M")
                args.add("-XX:G1ReservePercent=15")
                args.add("-XX:InitiatingHeapOccupancyPercent=35")
                args.add("-XX:+DisableExplicitGC")
            }

            GcPreset.SHENANDOAH_LOW_LATENCY -> {
                if (runtime == JvmRuntime.JAVA_8) {
                    args.add("-XX:+UseG1GC")
                    args.add("-XX:MaxGCPauseMillis=50")
                } else {
                    args.add("-XX:+UnlockExperimentalVMOptions")
                    args.add("-XX:+UseShenandoahGC")
                    args.add("-XX:ShenandoahGCHeuristics=compact")
                }
            }

            GcPreset.SERIAL_ULTRA_LOW -> {
                args.add("-XX:+UseSerialGC")
                args.add("-XX:+TieredCompilation")
                args.add("-XX:TieredStopAtLevel=1")
            }
        }

        // LWJGL 3 + GL4ES / ANGLE / Zink translation flags
        args.add("-Dorg.lwjgl.opengl.libname=${settings.renderer.libName}")
        args.add("-Dglfwstub.windowWidth=$windowWidth")
        args.add("-Dglfwstub.windowHeight=$windowHeight")
        args.add("-Djava.awt.headless=false")
        args.add("-Duser.home=$userHomePath")
        args.add("-Dfml.ignoreInvalidMinecraftCertificates=true")

        if (settings.customJvmArgs.isNotBlank()) {
            settings.customJvmArgs
                .split("\\s+".toRegex())
                .filter { it.isNotBlank() }
                .forEach { args.add(it) }
        }

        return args
    }

    fun buildClasspath(context: Context, detail: VersionDetail): String {
        val entries = LinkedHashSet<String>()
        val libRoot = File(context.filesDir, "libraries")

        detail.libraries.forEach { lib ->
            val rules = lib.rules
            if (rules != null) {
                var allowed = false
                for (rule in rules) {
                    val osName = rule.os?.name
                    if (osName == null || osName == "linux") {
                        allowed = rule.action == "allow"
                    }
                }
                if (!allowed) return@forEach
            }
            val relPath = lib.downloads?.artifact?.path ?: return@forEach
            val lower = relPath.lowercase()
            if (lower.contains("natives-windows") || lower.contains("natives-macos") || lower.contains("natives-osx")) {
                return@forEach
            }
            val file = File(libRoot, relPath)
            if (file.exists() && file.length() > 0L) {
                entries.add(file.absolutePath)
            }
        }

        val clientJar = File(context.filesDir, "instances/${detail.id}/${detail.id}.jar")
        if (clientJar.exists()) {
            entries.add(clientJar.absolutePath)
        }
        return entries.joinToString(File.pathSeparator)
    }

    fun buildGameArguments(
        gameDir: File,
        assetsDir: File,
        detail: VersionDetail,
        account: AccountModel
    ): List<String> {
        val assetIndexId = detail.assetIndex?.id ?: detail.assets ?: "legacy"
        val userType = if (account.isMicrosoft) "msa" else "legacy"

        // Support legacy `minecraftArguments` templates (1.6 – 1.12.2 / Old Beta wrappers)
        val legacyTemplate = detail.minecraftArguments
        if (!legacyTemplate.isNullOrBlank()) {
            val resolved = legacyTemplate
                .replace("\${auth_player_name}", account.username)
                .replace("\${version_name}", detail.id)
                .replace("\${game_directory}", gameDir.absolutePath)
                .replace("\${assets_root}", assetsDir.absolutePath)
                .replace("\${game_assets}", assetsDir.absolutePath)
                .replace("\${assets_index_name}", assetIndexId)
                .replace("\${auth_uuid}", account.uuid)
                .replace("\${auth_access_token}", account.accessToken)
                .replace("\${user_type}", userType)
                .replace("\${version_type}", detail.type)
                .replace("\${user_properties}", "{}")
            return resolved.split("\\s+".toRegex()).filter { it.isNotBlank() }
        }

        return listOf(
            "--username", account.username,
            "--version", detail.id,
            "--gameDir", gameDir.absolutePath,
            "--assetsDir", assetsDir.absolutePath,
            "--assetIndex", assetIndexId,
            "--uuid", account.uuid,
            "--accessToken", account.accessToken,
            "--userType", userType,
            "--versionType", detail.type
        )
    }

    fun buildEnvironmentVariables(
        settings: LauncherSettings,
        runtimeDirPath: String,
        nativesDirPath: String = "",
        libGlEsOverride: String? = null,
        lowEndGpuCompatMode: Boolean = false
    ): Map<String, String> {
        val ldPaths = buildList {
            if (nativesDirPath.isNotBlank()) add(nativesDirPath)
            add("$runtimeDirPath/lib")
            add("$runtimeDirPath/lib/server")
            add("$runtimeDirPath/lib/jli")
        }.joinToString(":")
        val env = linkedMapOf(
            "JAVA_HOME" to runtimeDirPath,
            "LIBGL_ES" to (libGlEsOverride ?: settings.renderer.glesVersion),
            "LIBGL_MIPMAP" to if (lowEndGpuCompatMode) "0" else "3",
            "LIBGL_NORMALIZE" to "1",
            "POJAV_RENDERER" to settings.renderer.name,
            "MESA_GL_VERSION_OVERRIDE" to if (lowEndGpuCompatMode) "2.1" else "4.3",
            "LD_LIBRARY_PATH" to ldPaths
        )
        if (lowEndGpuCompatMode) {
            env["LIBGL_NOERROR"] = "1"
            env["LIBGL_SHRINK"] = "1"
        }
        return env
    }

    fun buildLaunchCommand(
        context: Context,
        detail: VersionDetail,
        settings: LauncherSettings,
        account: AccountModel,
        runtime: JvmRuntime,
        windowWidth: Int = 1280,
        windowHeight: Int = 720,
        libGlEsOverride: String? = null,
        lowEndGpuCompatMode: Boolean = false,
        is32Bit: Boolean = false
    ): LaunchCommandSpec {
        val runtimeManager = JavaRuntimeManager(context)
        val runtimeDir = runtimeManager.runtimeDir(runtime)
        val nativesDir = runtimeManager.nativesDir()
        val gameDir = File(context.filesDir, "instances/${detail.id}")
        val assetsDir = File(context.filesDir, "assets")

        return LaunchCommandSpec(
            runtime = runtime,
            jvmFlags = buildJvmFlags(
                settings = settings,
                runtime = runtime,
                windowWidth = windowWidth,
                windowHeight = windowHeight,
                userHomePath = context.filesDir.absolutePath,
                is32Bit = is32Bit
            ),
            classpath = buildClasspath(context, detail),
            mainClass = detail.mainClass,
            gameArgs = buildGameArguments(gameDir, assetsDir, detail, account),
            environment = buildEnvironmentVariables(
                settings = settings,
                runtimeDirPath = runtimeDir.absolutePath,
                nativesDirPath = nativesDir.absolutePath,
                libGlEsOverride = libGlEsOverride,
                lowEndGpuCompatMode = lowEndGpuCompatMode
            )
        )
    }

    fun formatArgsPreview(
        settings: LauncherSettings,
        runtime: JvmRuntime,
        is32Bit: Boolean = false
    ): String = buildJvmFlags(settings, runtime, is32Bit = is32Bit).joinToString(" ")
}
