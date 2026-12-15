package com.example.engine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.ErrorCode
import com.example.LauncherModuleException
import com.example.data.model.DownloadArtifact
import com.example.data.model.LibraryEntry
import com.example.data.model.VersionArgItemAdapter
import com.example.data.model.VersionDetail
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipFile

@JsonClass(generateAdapter = true)
internal data class ForgePromotionsSlimDto(
    val homepage: String? = null,
    val promos: Map<String, String> = emptyMap()
)

@JsonClass(generateAdapter = true)
internal data class ForgeLegacyInstallSection(
    val filePath: String? = null,
    val path: String? = null
)

@JsonClass(generateAdapter = true)
internal data class ForgeInstallProfileDto(
    val libraries: List<LibraryEntry> = emptyList(),
    val versionInfo: VersionDetail? = null,
    val install: ForgeLegacyInstallSection? = null
)

data class ForgePromotionBuild(
    val mcVersion: String,
    val forgeVersion: String,
    val channel: String
) {
    val displayLabel: String
        get() = "$mcVersion • $forgeVersion ($channel)"
}

data class ForgeInstallResult(
    val profileId: String,
    val mcVersion: String,
    val forgeVersion: String,
    val installPathUsed: String,
    val profileJsonFile: File,
    val downloadedLibrariesCount: Int
)

/**
 * Forge Modloader Installer for kngoLauncher v3.1-beta (Virtual Env & Native Compatible).
 *
 * - Fetches official Forge builds from
 *   `https://files.minecraftforge.net/net/minecraftforge/forge/promotions_slim.json`
 *   (and supports local `forge-*-installer.jar` files via `ACTION_OPEN_DOCUMENT`).
 * - Installation Path 1 (**Fast Virtual Env Path**): If [VirtualWinEnvManager] is ready,
 *   runs `javaw.exe -jar forge-installer.jar --installClient` headlessly inside `<minecraftDir>`
 *   through Wine + Box64.
 * - Installation Path 2 (**Direct JSON Extraction Fallback**): Extracts `version.json` and
 *   `install_profile.json` (both modern 1.13+ and legacy 1.8.9/1.12.2 `versionInfo` formats),
 *   extracts bundled `maven/` jars from the installer, downloads required `maven.minecraftforge.net`
 *   libraries, ensures parent vanilla JSON/client JAR, and registers the Forge profile with `"inheritsFrom"`.
 */
object ForgeInstaller {

    const val FORGE_PROMOTIONS_URL =
        "https://files.minecraftforge.net/net/minecraftforge/forge/promotions_slim.json"
    const val FORGE_MAVEN_BASE = "https://maven.minecraftforge.net/"
    private const val USER_AGENT = "kngoLauncher-v3.1"
    private const val MAX_REDIRECTS = 8
    private const val BUFFER_SIZE = 16 * 1024

    private val POPULAR_MC_VERSIONS = listOf("1.20.1", "1.19.2", "1.18.2", "1.16.5", "1.12.2", "1.8.9")

    private val moshi: Moshi by lazy {
        Moshi.Builder()
            .add(VersionArgItemAdapter())
            .build()
    }
    private val detailAdapter by lazy { moshi.adapter(VersionDetail::class.java) }
    private val promotionsAdapter by lazy { moshi.adapter(ForgePromotionsSlimDto::class.java) }
    private val installProfileAdapter by lazy { moshi.adapter(ForgeInstallProfileDto::class.java) }

    fun parsePromotionsSlimJson(json: String): List<ForgePromotionBuild> {
        val dto = runCatching { promotionsAdapter.fromJson(json) }.getOrNull() ?: return emptyList()
        val parsed = dto.promos.entries.mapNotNull { (key, forgeVerRaw) ->
            val dashIdx = key.lastIndexOf('-')
            if (dashIdx <= 0) return@mapNotNull null
            val mcVer = key.substring(0, dashIdx).trim()
            val channel = key.substring(dashIdx + 1).trim()
            val forgeVer = forgeVerRaw.trim()
            if (mcVer.isNotEmpty() && forgeVer.isNotEmpty()) {
                ForgePromotionBuild(
                    mcVersion = mcVer,
                    forgeVersion = forgeVer,
                    channel = channel
                )
            } else {
                null
            }
        }
        return parsed.sortedWith(
            compareBy<ForgePromotionBuild>(
                {
                    val popIdx = POPULAR_MC_VERSIONS.indexOf(it.mcVersion)
                    if (popIdx >= 0) popIdx else POPULAR_MC_VERSIONS.size
                },
                { -versionSortKey(it.mcVersion) },
                { if (it.channel == "recommended") 0 else 1 }
            )
        )
    }

    fun resolveInstallerCandidateUrls(mcVersion: String, forgeVersion: String): List<String> {
        val cleanMc = mcVersion.trim()
        val cleanForge = forgeVersion.trim()
        val standard = "${FORGE_MAVEN_BASE}net/minecraftforge/forge/$cleanMc-$cleanForge/forge-$cleanMc-$cleanForge-installer.jar"
        val legacyWithSuffix = "${FORGE_MAVEN_BASE}net/minecraftforge/forge/$cleanMc-$cleanForge-$cleanMc/forge-$cleanMc-$cleanForge-$cleanMc-installer.jar"
        return listOf(standard, legacyWithSuffix).distinct()
    }

    suspend fun fetchPromotions(): Result<List<ForgePromotionBuild>> = withContext(Dispatchers.IO) {
        runCatching {
            val body = FabricInstaller.httpGetText(FORGE_PROMOTIONS_URL)
            val builds = parsePromotionsSlimJson(body)
            if (builds.isEmpty()) {
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_501,
                    message = "Forge promotions_slim.json contained no builds."
                )
            }
            builds
        }.recoverCatching { err ->
            if (err is LauncherModuleException) throw err
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Failed to fetch Forge builds from promotions_slim.json: ${err.message}",
                cause = err
            )
        }
    }

    suspend fun installOfficialForgeBuild(
        context: Context,
        mcVersion: String,
        forgeVersion: String,
        httpClient: OkHttpClient,
        onStatus: ((String) -> Unit)? = null
    ): Result<ForgeInstallResult> = withContext(Dispatchers.IO) {
        runCatching {
            val cacheDir = File(context.filesDir, "forge_cache").apply { mkdirs() }
            val installerFile = File(cacheDir, "forge-$mcVersion-$forgeVersion-installer.jar")
            try {
                onStatus?.invoke("Downloading Forge $mcVersion-$forgeVersion installer...")
                val candidates = resolveInstallerCandidateUrls(mcVersion, forgeVersion)
                var downloaded = false
                var lastErr: Throwable? = null
                for (url in candidates) {
                    try {
                        downloadFileWithManualRedirects(url, installerFile)
                        downloaded = true
                        break
                    } catch (t: Throwable) {
                        lastErr = t
                    }
                }
                if (!downloaded) {
                    throw LauncherModuleException(
                        errorCode = ErrorCode.ERR_501,
                        message = "Failed to download Forge installer for $mcVersion-$forgeVersion: ${lastErr?.message}",
                        cause = lastErr
                    )
                }
                installFromInstallerJar(
                    context = context,
                    installerJar = installerFile,
                    httpClient = httpClient,
                    expectedMcVersion = mcVersion,
                    expectedForgeVersion = forgeVersion,
                    onStatus = onStatus
                ).getOrThrow()
            } finally {
                runCatching { if (installerFile.exists()) installerFile.delete() }
            }
        }.recoverCatching { err ->
            if (err is LauncherModuleException) throw err
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Forge installation failed ($mcVersion-$forgeVersion): ${err.message}",
                cause = err
            )
        }
    }

    suspend fun installFromUri(
        context: Context,
        uri: Uri,
        httpClient: OkHttpClient,
        onStatus: ((String) -> Unit)? = null
    ): Result<ForgeInstallResult> = withContext(Dispatchers.IO) {
        runCatching {
            val cacheDir = File(context.filesDir, "forge_cache").apply { mkdirs() }
            val displayName = queryUriFileName(context, uri) ?: "forge-installer.jar"
            val tempJar = File(cacheDir, displayName)
            try {
                onStatus?.invoke("Copying $displayName...")
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw LauncherModuleException(
                        errorCode = ErrorCode.ERR_501,
                        message = "Unable to open selected Forge installer JAR: $uri"
                    )
                val buffer = ByteArray(BUFFER_SIZE)
                input.use { inStream ->
                    FileOutputStream(tempJar).use { outStream ->
                        while (true) {
                            val read = inStream.read(buffer)
                            if (read == -1) break
                            outStream.write(buffer, 0, read)
                        }
                    }
                }
                installFromInstallerJar(
                    context = context,
                    installerJar = tempJar,
                    httpClient = httpClient,
                    onStatus = onStatus
                ).getOrThrow()
            } finally {
                runCatching { if (tempJar.exists()) tempJar.delete() }
            }
        }.recoverCatching { err ->
            if (err is LauncherModuleException) throw err
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Failed to install Forge from local JAR: ${err.message}",
                cause = err
            )
        }
    }

    suspend fun installFromInstallerJar(
        context: Context,
        installerJar: File,
        httpClient: OkHttpClient,
        expectedMcVersion: String? = null,
        expectedForgeVersion: String? = null,
        onStatus: ((String) -> Unit)? = null
    ): Result<ForgeInstallResult> = withContext(Dispatchers.IO) {
        runCatching {
            if (!installerJar.exists() || installerJar.length() == 0L) {
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_501,
                    message = "Forge installer JAR not found or empty: ${installerJar.name}"
                )
            }

            val mcDir = VersionInstaller.resolveMinecraftDir(context)
            ensureLauncherProfilesJson(mcDir)

            val winEnvStatus = VirtualWinEnvManager(context).inspectStatus()
            if (winEnvStatus.isReady) {
                onStatus?.invoke("Virtual Windows Env detected — running javaw.exe --installClient...")
                val virtualAttempt = tryInstallViaVirtualWinEnv(
                    context = context,
                    envStatus = winEnvStatus,
                    installerJar = installerJar,
                    mcDir = mcDir,
                    expectedMcVersion = expectedMcVersion,
                    expectedForgeVersion = expectedForgeVersion,
                    httpClient = httpClient,
                    onStatus = onStatus
                )
                if (virtualAttempt != null) {
                    return@runCatching virtualAttempt
                }
                onStatus?.invoke("Virtual Env installer incomplete — switching to Direct JSON Extraction...")
            }

            installViaDirectJsonExtraction(
                context = context,
                installerJar = installerJar,
                mcDir = mcDir,
                httpClient = httpClient,
                expectedMcVersion = expectedMcVersion,
                expectedForgeVersion = expectedForgeVersion,
                onStatus = onStatus
            )
        }.recoverCatching { err ->
            if (err is LauncherModuleException) throw err
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Forge installer failed: ${err.message ?: err::class.java.simpleName}",
                cause = err
            )
        }
    }

    private suspend fun tryInstallViaVirtualWinEnv(
        context: Context,
        envStatus: VirtualWinEnvStatus,
        installerJar: File,
        mcDir: File,
        expectedMcVersion: String?,
        expectedForgeVersion: String?,
        httpClient: OkHttpClient,
        onStatus: ((String) -> Unit)?
    ): ForgeInstallResult? {
        val wineBin = envStatus.wineBinary ?: return null
        val javaExe = envStatus.windowsJavaExe ?: return null
        if (envStatus.requiresBox64 && envStatus.box64Binary == null) return null

        val versionsDir = File(mcDir, "versions").apply { mkdirs() }
        val beforeFolders = versionsDir.listFiles()?.map { it.name }?.toSet().orEmpty()

        val hasModernVersionJson = ZipFile(installerJar).use { zip ->
            zip.getEntry("version.json") != null
        }

        val cmd = buildList {
            if (envStatus.requiresBox64) add(envStatus.box64Binary!!.absolutePath)
            add(wineBin.absolutePath)
            add(VirtualWinLauncher.toWinePath(javaExe.absolutePath))
            add("-Xmx512M")
            add("-Djava.awt.headless=true")
            add("-Duser.home=${VirtualWinLauncher.toWinePath(mcDir.absolutePath)}")
            add("-jar")
            add(VirtualWinLauncher.toWinePath(installerJar.absolutePath))
            add("--installClient")
            if (hasModernVersionJson) {
                add(VirtualWinLauncher.toWinePath(mcDir.absolutePath))
            }
        }

        return runCatching {
            val env = VirtualWinLauncher.buildHeadlessEnvironment(
                envStatus = envStatus,
                settings = com.example.data.prefs.LauncherPreferences(context).getSettings(),
                nativesDir = JavaRuntimeManager(context).nativesDir(envStatus.abiFolder)
            ).toMutableMap().apply {
                put("APPDATA", VirtualWinLauncher.toWinePath(mcDir.parentFile?.absolutePath ?: mcDir.absolutePath))
            }

            val proc = ProcessBuilder(cmd)
                .directory(mcDir)
                .redirectErrorStream(true)
                .apply { environment().putAll(env) }
                .start()

            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    JvmBridge.appendLatestLog(context, "[Forge/Wine] $line")
                }
            }
            val exitCode = proc.waitFor()
            if (exitCode != 0) {
                JvmBridge.appendLatestLog(context, "[Forge/Wine] Installer exited with code $exitCode")
                return null
            }

            val newFolders = versionsDir.listFiles()
                ?.filter { it.isDirectory && it.name !in beforeFolders }
                .orEmpty()
            val candidateJson = newFolders
                .map { File(it, "${it.name}.json") }
                .firstOrNull { it.exists() && it.length() > 0L }
                ?: return null

            val detail = detailAdapter.fromJson(candidateJson.readText()) ?: return null
            val downloader = AssetDownloader(httpClient)
            val versionInstaller = VersionInstaller(context, httpClient, moshi, downloader)
            onStatus?.invoke("Finalizing parent manifest for ${detail.id}...")
            versionInstaller.resolveWithParentInheritance(detail)

            ForgeInstallResult(
                profileId = detail.id,
                mcVersion = detail.inheritsFrom ?: expectedMcVersion ?: "unknown",
                forgeVersion = expectedForgeVersion ?: detail.id.substringAfter("forge-", "custom"),
                installPathUsed = "Virtual Windows Env (javaw.exe --installClient)",
                profileJsonFile = candidateJson,
                downloadedLibrariesCount = detail.libraries.size
            )
        }.getOrNull()
    }

    /**
     * Extracts `version.json` and `install_profile.json` directly from a Forge installer JAR
     * (supporting both modern 1.13+ `version.json` + `install_profile.json` and legacy
     * 1.8.9/1.12.2 `install_profile.json` -> `versionInfo`), extracts bundled `maven/` JARs,
     * and downloads required `maven.minecraftforge.net` libraries.
     */
    fun installViaDirectJsonExtraction(
        context: Context,
        installerJar: File,
        mcDir: File,
        httpClient: OkHttpClient,
        expectedMcVersion: String? = null,
        expectedForgeVersion: String? = null,
        onStatus: ((String) -> Unit)? = null
    ): ForgeInstallResult {
        ensureLauncherProfilesJson(mcDir)
        val libRoot = File(mcDir, "libraries").apply { mkdirs() }
        val buffer = ByteArray(BUFFER_SIZE)

        var rawVersionJson: String? = null
        var rawInstallProfileJson: String? = null
        var legacyUniversalEntryName: String? = null

        ZipFile(installerJar).use { zip ->
            zip.getEntry("version.json")?.let { entry ->
                rawVersionJson = zip.getInputStream(entry).bufferedReader().use { it.readText() }
            }
            zip.getEntry("install_profile.json")?.let { entry ->
                rawInstallProfileJson = zip.getInputStream(entry).bufferedReader().use { it.readText() }
            }

            // Extract any bundled `maven/...` artifacts inside the Forge installer directly into `libraries/`
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name.replace('\\', '/')
                if (name.startsWith("maven/")) {
                    val relPath = name.removePrefix("maven/").trimStart('/')
                    if (relPath.isNotBlank() && !relPath.contains("..")) {
                        val dest = File(libRoot, relPath)
                        dest.parentFile?.mkdirs()
                        zip.getInputStream(entry).use { inStream ->
                            FileOutputStream(dest).use { outStream ->
                                while (true) {
                                    val read = inStream.read(buffer)
                                    if (read == -1) break
                                    outStream.write(buffer, 0, read)
                                }
                            }
                        }
                    }
                }
            }

            val installProfileText = rawInstallProfileJson
            if (rawVersionJson == null && installProfileText != null) {
                val profileDto = runCatching { installProfileAdapter.fromJson(installProfileText) }.getOrNull()
                val versionInfo = profileDto?.versionInfo
                    ?: throw LauncherModuleException(
                        errorCode = ErrorCode.ERR_501,
                        message = "Forge installer JAR missing both version.json and legacy versionInfo."
                    )
                val normalizedLibs = versionInfo.libraries.map { lib ->
                    val rawUrl = lib.url
                    val normUrl = if (rawUrl != null) normalizeForgeMavenUrl(rawUrl) else null
                    val artifact = lib.downloads?.artifact
                    val normDownloads = if (artifact != null && artifact.url.startsWith("http://")) {
                        lib.downloads.copy(artifact = artifact.copy(url = normalizeForgeMavenUrl(artifact.url)))
                    } else {
                        lib.downloads
                    }
                    lib.copy(url = normUrl, downloads = normDownloads)
                }
                rawVersionJson = detailAdapter.toJson(versionInfo.copy(libraries = normalizedLibs))

                val installObj = profileDto.install
                val filePath = installObj?.filePath.orEmpty()
                val coordPath = installObj?.path.orEmpty()
                if (filePath.isNotBlank() && coordPath.isNotBlank()) {
                    val relMavenPath = VersionInstaller.mavenPathFromCoordinate(coordPath)
                    val jarEntry = zip.getEntry(filePath)
                    if (jarEntry != null && relMavenPath != null) {
                        legacyUniversalEntryName = filePath
                        val dest = File(libRoot, relMavenPath)
                        dest.parentFile?.mkdirs()
                        zip.getInputStream(jarEntry).use { inStream ->
                            FileOutputStream(dest).use { outStream ->
                                while (true) {
                                    val read = inStream.read(buffer)
                                    if (read == -1) break
                                    outStream.write(buffer, 0, read)
                                }
                            }
                        }
                    }
                }
            }
        }

        val finalVersionJson = rawVersionJson
            ?: throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Selected JAR (${installerJar.name}) does not contain a valid Forge version.json or install_profile.json."
            )

        val detail = detailAdapter.fromJson(finalVersionJson)
            ?: throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Unable to parse extracted Forge version.json for ${installerJar.name}."
            )

        val profileId = detail.id.ifBlank {
            "${expectedMcVersion ?: "1.20.1"}-forge-${expectedForgeVersion ?: "custom"}"
        }
        val versionDir = File(mcDir, "versions/$profileId").apply { mkdirs() }
        val profileJsonFile = File(versionDir, "$profileId.json")
        profileJsonFile.writeText(finalVersionJson)

        val installProfileLibraries = rawInstallProfileJson
            ?.let { parseInstallProfileLibraries(it) }
            .orEmpty()

        val downloader = AssetDownloader(httpClient)
        val versionInstaller = VersionInstaller(context, httpClient, moshi, downloader)
        val combinedLibraries = (detail.libraries + installProfileLibraries)
        val artifacts = versionInstaller.resolveCrossPlatformLibraries(
            detail.copy(libraries = combinedLibraries)
        )

        val downloadEntries = artifacts.mapIndexedNotNull { idx, artifact ->
            val relPath = (artifact.path ?: "forge_lib_$idx.jar").trimStart('/')
            val dest = File(libRoot, relPath)
            // Skip downloading if bundled inside installer or already present
            if (dest.exists() && dest.length() > 0L) return@mapIndexedNotNull null
            DownloadEntry(
                url = normalizeForgeMavenUrl(artifact.url),
                destination = dest,
                expectedSha1 = artifact.sha1.takeIf { it.isNotBlank() },
                expectedSize = artifact.size,
                label = relPath.substringAfterLast('/')
            )
        }

        if (downloadEntries.isNotEmpty()) {
            onStatus?.invoke("Downloading ${downloadEntries.size} Forge libraries...")
            kotlinx.coroutines.runBlocking {
                downloader.downloadAll(
                    entries = downloadEntries,
                    phaseLabel = "Downloading Forge libraries ($profileId)"
                ).onFailure { err ->
                    throw LauncherModuleException(
                        errorCode = ErrorCode.ERR_501,
                        message = "Failed to download Forge libraries for $profileId: ${err.message}",
                        cause = err
                    )
                }
            }
        }

        // Ensure parent vanilla JSON + client JAR when parent is specified
        val parentMc = detail.inheritsFrom ?: expectedMcVersion ?: "unknown"
        if (!detail.inheritsFrom.isNullOrBlank()) {
            onStatus?.invoke("Resolving parent Minecraft $parentMc manifest...")
            kotlinx.coroutines.runBlocking {
                val (merged, _) = versionInstaller.resolveWithParentInheritance(detail)
                val clientJar = VersionInstaller.resolveClientJar(mcDir, merged)
                if (!clientJar.exists() || clientJar.length() == 0L) {
                    merged.downloads?.client?.let { clientArtifact ->
                        downloader.downloadAll(
                            entries = listOf(
                                DownloadEntry(
                                    url = clientArtifact.url,
                                    destination = clientJar,
                                    expectedSha1 = clientArtifact.sha1,
                                    expectedSize = clientArtifact.size,
                                    label = clientJar.name
                                )
                            ),
                            phaseLabel = "Downloading base $parentMc client"
                        ).getOrThrow()
                    }
                }
            }
        }

        val resolvedForgeVer = expectedForgeVersion
            ?: detail.id.substringAfter("forge-", "").takeIf { it.isNotBlank() }
            ?: legacyUniversalEntryName.orEmpty().ifBlank { "custom" }

        onStatus?.invoke("Forge profile $profileId registered!")
        return ForgeInstallResult(
            profileId = profileId,
            mcVersion = parentMc,
            forgeVersion = resolvedForgeVer,
            installPathUsed = "Direct JSON Extraction (version.json + install_profile.json)",
            profileJsonFile = profileJsonFile,
            downloadedLibrariesCount = downloadEntries.size
        )
    }

    fun parseInstallProfileLibraries(installProfileJson: String): List<LibraryEntry> {
        val dto = runCatching { installProfileAdapter.fromJson(installProfileJson) }.getOrNull()
            ?: return emptyList()
        return dto.libraries.map { entry ->
            val artifact = entry.downloads?.artifact
            if (artifact != null && artifact.url.startsWith("http://")) {
                entry.copy(
                    downloads = entry.downloads.copy(
                        artifact = artifact.copy(url = normalizeForgeMavenUrl(artifact.url))
                    )
                )
            } else {
                entry
            }
        }
    }

    fun ensureLauncherProfilesJson(mcDir: File): File {
        mcDir.mkdirs()
        val file = File(mcDir, "launcher_profiles.json")
        if (!file.exists() || file.length() == 0L) {
            file.writeText(
                """
                {
                  "profiles": {
                    "kngoLauncher": {
                      "name": "kngoLauncher",
                      "type": "custom",
                      "lastVersionId": "latest-release"
                    }
                  },
                  "selectedProfile": "kngoLauncher",
                  "clientToken": "00000000-0000-0000-0000-000000000000"
                }
                """.trimIndent()
            )
        }
        return file
    }

    private fun normalizeForgeMavenUrl(url: String): String =
        if (url.startsWith("http://files.minecraftforge.net/maven/")) {
            url.replaceFirst("http://files.minecraftforge.net/maven/", FORGE_MAVEN_BASE)
        } else if (url.startsWith("http://")) {
            url.replaceFirst("http://", "https://")
        } else {
            url
        }

    private fun downloadFileWithManualRedirects(initialUrl: String, destination: File) {
        destination.parentFile?.mkdirs()
        var currentUrl = initialUrl
        var redirects = 0
        val buffer = ByteArray(BUFFER_SIZE)

        while (true) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 45_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "*/*")
            }
            try {
                val code = conn.responseCode
                if (code in listOf(
                        HttpURLConnection.HTTP_MOVED_PERM,
                        HttpURLConnection.HTTP_MOVED_TEMP,
                        HttpURLConnection.HTTP_SEE_OTHER,
                        307,
                        308
                    )
                ) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("Redirect ($code) missing Location header for $currentUrl")
                    if (++redirects > MAX_REDIRECTS) {
                        throw IOException("Too many redirects (> $MAX_REDIRECTS) for $initialUrl")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code !in 200..299) {
                    throw IOException("HTTP $code downloading $currentUrl")
                }
                BufferedInputStream(conn.inputStream, BUFFER_SIZE).use { input ->
                    FileOutputStream(destination).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
                return
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun queryUriFileName(context: Context, uri: Uri): String? {
        var name: String? = null
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = cursor.getString(idx)
                }
            }
        }
        return name ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun versionSortKey(mcVersion: String): Long {
        val parts = mcVersion.split('.').mapNotNull { it.takeWhile(Char::isDigit).toIntOrNull() }
        val maj = parts.getOrElse(0) { 0 }.toLong()
        val min = parts.getOrElse(1) { 0 }.toLong()
        val pat = parts.getOrElse(2) { 0 }.toLong()
        return (maj * 1_000_000L) + (min * 1_000L) + pat
    }
}
