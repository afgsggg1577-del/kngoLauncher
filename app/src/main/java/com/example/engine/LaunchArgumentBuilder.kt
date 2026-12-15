package com.example.engine

import android.content.Context
import com.example.data.model.AccountModel
import com.example.data.model.GcPreset
import com.example.data.model.JvmRuntime
import com.example.data.model.LauncherSettings
import com.example.data.model.LibraryRule
import com.example.data.model.VersionArgItem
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
 * Dynamically builds the complete JVM launch flags, classpath (including Android-patched `lwjgl.jar`
 * wrapper classes if present), native environment variables (`JAVA_HOME`, `LD_LIBRARY_PATH`,
 * `LIBGL_ES`, `LIBGL_MIPMAP`, `LIBGL_NORMALIZE`, `ORG_LWJGL_OPENGL_LIBNAME`), and Minecraft game
 * arguments targeting `<minecraftDir>` (`getExternalFilesDir(null)/.minecraft`).
 */
object LaunchArgumentBuilder {

    fun buildJvmFlags(
        settings: LauncherSettings,
        runtime: JvmRuntime,
        windowWidth: Int = 1280,
        windowHeight: Int = 720,
        userHomePath: String = "/data/user/0/kngolauncher",
        is32Bit: Boolean = false,
        nativesDirPath: String = ""
    ): List<String> {
        val args = mutableListOf<String>()
        if (settings.isUltraLowEndModeEnabled) {
            args.add("-Xmx${PotatoModeManager.ULTRA_LOW_XMX_MB}M")
            args.add("-Xms${PotatoModeManager.ULTRA_LOW_XMS_MB}M")
            args.add("-XX:+UseSerialGC")
            if (is32Bit) {
                args.add("-Xss512k")
                args.add("-XX:ReservedCodeCacheSize=128M")
            }
        } else {
            val requestedMaxMb = settings.allocatedRamMb.coerceIn(512, 2048)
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
        }

        // LWJGL 3 + GL4ES / ANGLE / Zink translation flags
        args.add("-Dorg.lwjgl.opengl.libname=${settings.renderer.libName}")
        if (nativesDirPath.isNotBlank()) {
            args.add("-Djava.library.path=$nativesDirPath")
            args.add("-Dorg.lwjgl.librarypath=$nativesDirPath")
        }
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

    fun resolveEffectiveDetail(context: Context, detail: VersionDetail): VersionDetail {
        if (detail.inheritsFrom.isNullOrBlank()) return detail
        val mcDir = VersionInstaller.resolveMinecraftDir(context)
        return VersionInstaller.resolveMergedVersionDetail(mcDir, detail)
    }

    fun buildDetailJvmFlags(
        detail: VersionDetail,
        libraryDirPath: String,
        classpathSeparator: String = File.pathSeparator,
        nativesDirPath: String = ""
    ): List<String> {
        val rawJvm = detail.arguments?.jvm.orEmpty()
        if (rawJvm.isEmpty()) return emptyList()

        val resolved = mutableListOf<String>()
        fun substituteJvmToken(token: String): String = token
            .replace("\${library_directory}", libraryDirPath)
            .replace("\${classpath_separator}", classpathSeparator)
            .replace("\${version_name}", detail.id)
            .replace("\${natives_directory}", nativesDirPath)
            .replace("\${launcher_name}", "kngoLauncher")
            .replace("\${launcher_version}", "3.1")

        var skipNextClasspath = false
        for (item in rawJvm) {
            val tokens = when (item) {
                is VersionArgItem.Literal -> listOf(item.value)
                is VersionArgItem.Conditional -> if (evaluateArgRules(item.rules)) item.values else emptyList()
            }
            for (raw in tokens) {
                if (raw.isBlank()) continue
                if (skipNextClasspath) {
                    skipNextClasspath = false
                    continue
                }
                if (raw == "-cp" || raw == "-classpath") {
                    skipNextClasspath = true
                    continue
                }
                if (raw == "\${classpath}" ||
                    raw.startsWith("-Djava.library.path=") ||
                    raw.startsWith("-Dminecraft.launcher.")
                ) {
                    continue
                }
                resolved.add(substituteJvmToken(raw))
            }
        }
        return resolved
    }

    fun buildClasspath(context: Context, detail: VersionDetail): String {
        val effective = resolveEffectiveDetail(context, detail)
        val entries = LinkedHashSet<String>()
        val runtimeManager = JavaRuntimeManager(context)
        runtimeManager.findLwjglWrapperJar()?.let { wrapperJar ->
            entries.add(wrapperJar.absolutePath)
        }

        val mcDir = VersionInstaller.resolveMinecraftDir(context)
        val libRoot = File(mcDir, "libraries")

        effective.libraries.forEach { lib ->
            if (!VersionInstaller.isLibraryAllowedOnAndroid(lib)) return@forEach
            val relPath = VersionInstaller.resolveLibraryArtifact(lib)?.path ?: return@forEach
            val lower = relPath.lowercase()
            if (lower.contains("natives-windows") || lower.contains("natives-macos") || lower.contains("natives-osx")) {
                return@forEach
            }
            val file = File(libRoot, relPath)
            if (file.exists() && file.length() > 0L) {
                entries.add(file.absolutePath)
            }
        }

        val clientJar = VersionInstaller.resolveClientJar(mcDir, effective)
        if (clientJar.exists() && clientJar.length() > 0L) {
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
        val effective = if (!detail.inheritsFrom.isNullOrBlank() &&
            detail.arguments == null &&
            detail.minecraftArguments == null
        ) {
            VersionInstaller.resolveMergedVersionDetail(gameDir, detail)
        } else {
            detail
        }
        val assetIndexId = effective.assetIndex?.id ?: effective.assets ?: "legacy"
        val userType = if (account.isMicrosoft) "msa" else "legacy"

        fun substitutePlaceholders(token: String): String = token
            .replace("\${auth_player_name}", account.username)
            .replace("\${version_name}", effective.id)
            .replace("\${game_directory}", gameDir.absolutePath)
            .replace("\${assets_root}", assetsDir.absolutePath)
            .replace("\${game_assets}", assetsDir.absolutePath)
            .replace("\${assets_index_name}", assetIndexId)
            .replace("\${auth_uuid}", account.uuid)
            .replace("\${auth_access_token}", account.accessToken)
            .replace("\${auth_xuid}", "0")
            .replace("\${clientid}", "kngolauncher")
            .replace("\${user_type}", userType)
            .replace("\${version_type}", effective.type)
            .replace("\${user_properties}", "{}")

        // 1. Modern JSON `arguments.game` (1.13+ through 1.21.x & 26.x, plus merged Fabric/Forge)
        val modernGameArgs = effective.arguments?.game.orEmpty()
        if (modernGameArgs.isNotEmpty()) {
            val resolvedArgs = mutableListOf<String>()
            for (item in modernGameArgs) {
                when (item) {
                    is VersionArgItem.Literal -> {
                        if (item.value.isNotBlank()) {
                            resolvedArgs.add(substitutePlaceholders(item.value))
                        }
                    }
                    is VersionArgItem.Conditional -> {
                        if (evaluateArgRules(item.rules)) {
                            item.values.forEach { raw ->
                                if (raw.isNotBlank()) {
                                    resolvedArgs.add(substitutePlaceholders(raw))
                                }
                            }
                        }
                    }
                }
            }
            if (resolvedArgs.isNotEmpty()) {
                return resolvedArgs
            }
        }

        // 2. Legacy `minecraftArguments` templates (Old Alpha/Beta wrappers, 1.6 – 1.12.2, legacy Forge)
        val legacyTemplate = effective.minecraftArguments
        if (!legacyTemplate.isNullOrBlank()) {
            return substitutePlaceholders(legacyTemplate)
                .split("\\s+".toRegex())
                .filter { it.isNotBlank() }
        }

        // 3. Fallback when JSON omits explicit argument template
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

    private fun evaluateArgRules(rules: List<LibraryRule>): Boolean {
        if (rules.isEmpty()) return true
        var allowed = false
        for (rule in rules) {
            val features = rule.features
            if (features != null && features.values.any { it }) {
                continue
            }
            val osName = rule.os?.name?.lowercase()
            val applies = osName == null || osName == "linux"
            if (applies) {
                allowed = rule.action == "allow"
            }
        }
        return allowed
    }

    fun buildEnvironmentVariables(
        settings: LauncherSettings,
        runtimeDirPath: String,
        nativesDirPath: String = "",
        jreSubArch: String = "aarch64",
        libGlEsOverride: String? = null,
        lowEndGpuCompatMode: Boolean = false
    ): Map<String, String> {
        val ldPaths = buildList {
            if (nativesDirPath.isNotBlank()) add(nativesDirPath)
            add("$runtimeDirPath/lib/$jreSubArch")
            add("$runtimeDirPath/lib/$jreSubArch/server")
            add("$runtimeDirPath/lib/$jreSubArch/jli")
            add("$runtimeDirPath/lib")
            add("$runtimeDirPath/lib/server")
            add("$runtimeDirPath/lib/jli")
        }.distinct().joinToString(":")
        val useLowMemGl = lowEndGpuCompatMode || settings.isUltraLowEndModeEnabled
        val env = linkedMapOf(
            "JAVA_HOME" to runtimeDirPath,
            "LIBGL_ES" to (libGlEsOverride ?: settings.renderer.glesVersion),
            "LIBGL_MIPMAP" to if (useLowMemGl) "0" else "3",
            "LIBGL_NORMALIZE" to "1",
            "ORG_LWJGL_OPENGL_LIBNAME" to settings.renderer.libName,
            "POJAV_RENDERER" to settings.renderer.name,
            "MESA_GL_VERSION_OVERRIDE" to if (useLowMemGl) "2.1" else "4.3",
            "LD_LIBRARY_PATH" to ldPaths
        )
        if (useLowMemGl) {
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
        val mcDir = VersionInstaller.resolveMinecraftDir(context)
        val gameDir = mcDir
        val assetsDir = File(mcDir, "assets")

        val effective = resolveEffectiveDetail(context, detail)

        runCatching {
            OfflineSkinManager.prepareSkinPackForLaunch(
                context = context,
                minecraftDir = gameDir,
                isOfflineAccount = !account.isMicrosoft
            )
        }

        val baseFlags = buildJvmFlags(
            settings = settings,
            runtime = runtime,
            windowWidth = windowWidth,
            windowHeight = windowHeight,
            userHomePath = mcDir.absolutePath,
            is32Bit = is32Bit,
            nativesDirPath = nativesDir.absolutePath
        )
        val detailFlags = buildDetailJvmFlags(
            detail = effective,
            libraryDirPath = File(mcDir, "libraries").absolutePath,
            classpathSeparator = File.pathSeparator,
            nativesDirPath = nativesDir.absolutePath
        )

        return LaunchCommandSpec(
            runtime = runtime,
            jvmFlags = (baseFlags + detailFlags).distinct(),
            classpath = buildClasspath(context, effective),
            mainClass = effective.mainClass,
            gameArgs = buildGameArguments(gameDir, assetsDir, effective, account),
            environment = buildEnvironmentVariables(
                settings = settings,
                runtimeDirPath = runtimeDir.absolutePath,
                nativesDirPath = nativesDir.absolutePath,
                jreSubArch = runtimeManager.jreSubArchFolder(),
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
