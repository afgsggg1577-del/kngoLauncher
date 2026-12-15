package com.example.engine

import android.content.Context
import com.example.ErrorCode
import com.example.LauncherModuleException
import com.example.data.model.AssetIndexFile
import com.example.data.model.DownloadArtifact
import com.example.data.model.DownloadProgress
import com.example.data.model.ExecutionBackend
import com.example.data.model.JvmRuntime
import com.example.data.model.LibraryEntry
import com.example.data.model.VersionArgItemAdapter
import com.example.data.model.VersionDetail
import com.example.data.model.VersionEntry
import com.squareup.moshi.Moshi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

data class InstalledVersionPackage(
    val detail: VersionDetail,
    val clientJar: File,
    val libraries: List<File>,
    val assetsDir: File,
    val assetIndexId: String,
    val requiredRuntime: JvmRuntime,
    val runtimeFetchError: String? = null,
    val runtimeErrorCode: ErrorCode? = null
)

/**
 * Full Version JSON Parser & Installer (Old Alpha / Old Beta through Latest Releases & Snapshots).
 * - Downloads and parses `<version>.json` from a `VersionEntry` URL in Mojang `version_manifest_v2.json`.
 * - Stores all game artifacts cleanly in `<minecraftDir>` (`getExternalFilesDir(null)/.minecraft`):
 *   - Client JAR: `versions/<id>/<id>.jar`
 *   - Libraries: `libraries/<path>` (excluding Windows & macOS desktop-only natives)
 *   - Assets: `assets/indexes/<id>.json` & `assets/objects/<first2hex>/<fullhash>`
 * - Downloads all asset objects via bounded `AssetDownloader` (max 4 workers) with SHA-1 verification.
 */
class VersionInstaller(
    private val context: Context,
    private val httpClient: OkHttpClient,
    baseMoshi: Moshi,
    private val assetDownloader: AssetDownloader = AssetDownloader(httpClient),
    private val runtimeManager: JavaRuntimeManager = JavaRuntimeManager(context)
) {
    private val moshi: Moshi = baseMoshi.newBuilder()
        .add(VersionArgItemAdapter())
        .build()

    private val detailAdapter = moshi.adapter(VersionDetail::class.java)
    private val assetIndexAdapter = moshi.adapter(AssetIndexFile::class.java)

    val progress: StateFlow<DownloadProgress> = assetDownloader.progress

    fun minecraftDir(): File = resolveMinecraftDir(context)

    fun versionDir(versionId: String): File =
        File(minecraftDir(), "versions/$versionId").apply { mkdirs() }

    fun librariesDir(): File =
        File(minecraftDir(), "libraries").apply { mkdirs() }

    fun assetsDir(): File =
        File(minecraftDir(), "assets").apply { mkdirs() }

    fun assetsIndexesDir(): File =
        File(assetsDir(), "indexes").apply { mkdirs() }

    fun assetsObjectsDir(): File =
        File(assetsDir(), "objects").apply { mkdirs() }

    fun isVersionInstalled(versionId: String): Boolean =
        Companion.isVersionInstalled(minecraftDir(), versionId)

    suspend fun fetchAndParseVersionJson(entry: VersionEntry): VersionDetail =
        withContext(Dispatchers.IO) {
            val localJson = File(versionDir(entry.id), "${entry.id}.json")
            if (localJson.exists() && localJson.length() > 0L) {
                val shaValid = entry.sha1.isNullOrBlank() || assetDownloader.verifySha1(localJson, entry.sha1)
                if (shaValid) {
                    runCatching { detailAdapter.fromJson(localJson.readText()) }
                        .getOrNull()
                        ?.let { return@withContext it }
                }
            }

            if (entry.url.startsWith("file:", ignoreCase = true)) {
                val file = runCatching { File(java.net.URI(entry.url)) }.getOrNull()
                if (file != null && file.exists()) {
                    return@withContext detailAdapter.fromJson(file.readText())
                        ?: throw IOException("Failed to parse local profile ${entry.id}.json")
                }
                throw IOException("Local profile JSON not found for ${entry.id}")
            }

            val request = Request.Builder().url(entry.url).build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code} fetching ${entry.id}.json")
                }
                val body = response.body?.string()
                    ?: throw IOException("Empty ${entry.id}.json body")
                val detail = detailAdapter.fromJson(body)
                    ?: throw IOException("Failed to parse ${entry.id}.json")
                localJson.parentFile?.mkdirs()
                localJson.writeText(body)
                if (!entry.sha1.isNullOrBlank() && !assetDownloader.verifySha1(localJson, entry.sha1)) {
                    localJson.delete()
                    throw LauncherModuleException(
                        errorCode = ErrorCode.ERR_102,
                        message = "SHA-1 mismatch for ${entry.id}.json"
                    )
                }
                detail
            }
        }

    /**
     * Resolves any `"inheritsFrom"` parent chain (e.g. Fabric or Forge -> vanilla `1.21.4`),
     * fetching missing parent `<parent>.json` manifests from Mojang if needed, and returns
     * the merged [VersionDetail] alongside the version ID whose `versions/<id>/<id>.jar`
     * should store `downloads.client`.
     */
    suspend fun resolveWithParentInheritance(
        rawDetail: VersionDetail,
        visited: MutableSet<String> = linkedSetOf()
    ): Pair<VersionDetail, String> = withContext(Dispatchers.IO) {
        val parentId = rawDetail.inheritsFrom?.trim()?.takeIf { it.isNotBlank() }
        if (parentId == null || !visited.add(rawDetail.id)) {
            return@withContext rawDetail to rawDetail.id
        }

        val parentJsonFile = File(versionDir(parentId), "$parentId.json")
        val rawParent = if (parentJsonFile.exists() && parentJsonFile.length() > 0L) {
            runCatching { detailAdapter.fromJson(parentJsonFile.readText()) }.getOrNull()
        } else {
            null
        } ?: run {
            val manifestRepo = com.example.data.remote.MojangRepository(context, httpClient, moshi)
            val manifest = manifestRepo.fetchVersionManifest(forceRefresh = false)
            val parentEntry = manifest.versions.firstOrNull { it.id == parentId }
                ?: manifestRepo.fetchVersionManifest(forceRefresh = true).versions.firstOrNull { it.id == parentId }
                ?: throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_501,
                    message = "Parent Minecraft version '$parentId' (required by ${rawDetail.id}) was not found in Mojang manifest."
                )
            fetchAndParseVersionJson(parentEntry)
        }

        val (resolvedParent, parentClientId) = resolveWithParentInheritance(rawParent, visited)
        val merged = mergeVersionDetails(parent = resolvedParent, child = rawDetail)
        val clientJarTargetId = if (rawDetail.downloads?.client != null) rawDetail.id else parentClientId
        merged to clientJarTargetId
    }

    /**
     * Downloads client JAR, Maven libraries, asset index, and all asset objects into `<minecraftDir>`,
     * resolves `"inheritsFrom"` parent profiles (Fabric / Forge), and ensures the required
     * PojavLauncher JRE or Virtual Windows Environment is ready.
     */
    suspend fun installVersion(
        entry: VersionEntry,
        assetObjectLimit: Int = 0,
        runtimeOverride: JvmRuntime? = null,
        executionBackend: ExecutionBackend = ExecutionBackend.NATIVE_ANDROID,
        onProgress: ((DownloadProgress) -> Unit)? = null
    ): Result<InstalledVersionPackage> = withContext(Dispatchers.IO) {
        runCatching {
            val rawDetail = try {
                fetchAndParseVersionJson(entry)
            } catch (e: LauncherModuleException) {
                throw e
            } catch (e: Throwable) {
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_101,
                    message = "Failed to fetch or parse ${entry.id}.json: ${e.message}",
                    cause = e
                )
            }

            val (detail, clientJarVersionId) = resolveWithParentInheritance(rawDetail)

            val requiredRuntime = runtimeOverride ?: JavaRuntimeManager.selectRuntimeForVersion(
                versionId = detail.inheritsFrom ?: detail.id,
                versionType = detail.type,
                manifestJavaMajor = detail.javaVersion?.majorVersion
            )

            val coreDownloads = mutableListOf<DownloadEntry>()
            val clientJar = File(versionDir(clientJarVersionId), "$clientJarVersionId.jar")
            val clientArtifact = detail.downloads?.client
                ?: throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_101,
                    message = "Version ${detail.id}.json is missing downloads.client artifact."
                )

            coreDownloads.add(
                DownloadEntry(
                    url = clientArtifact.url,
                    destination = clientJar,
                    expectedSha1 = clientArtifact.sha1,
                    expectedSize = clientArtifact.size,
                    label = "$clientJarVersionId.jar"
                )
            )

            val resolvedLibraries = resolveCrossPlatformLibraries(detail)
            val libRoot = librariesDir()
            val canonicalLibRoot = libRoot.canonicalPath
            val canonicalLibPrefix = if (canonicalLibRoot.endsWith(File.separator)) {
                canonicalLibRoot
            } else {
                canonicalLibRoot + File.separator
            }
            val libraryFiles = mutableListOf<File>()
            resolvedLibraries.forEachIndexed { index, artifact ->
                val relPath = (artifact.path ?: "unnamed_$index.jar").trimStart('/')
                val dest = File(libRoot, relPath)
                if (!dest.canonicalPath.startsWith(canonicalLibPrefix)) {
                    throw SecurityException("Blocked library path traversal: $relPath")
                }
                libraryFiles.add(dest)
                coreDownloads.add(
                    DownloadEntry(
                        url = artifact.url,
                        destination = dest,
                        expectedSha1 = artifact.sha1,
                        expectedSize = artifact.size,
                        label = dest.name
                    )
                )
            }

            var assetIndexFile: File? = null
            val assetIndexId = detail.assetIndex?.id ?: detail.assets ?: "legacy"
            detail.assetIndex?.let { indexInfo ->
                val idxFile = File(assetsIndexesDir(), "${indexInfo.id}.json")
                assetIndexFile = idxFile
                coreDownloads.add(
                    DownloadEntry(
                        url = indexInfo.url,
                        destination = idxFile,
                        expectedSha1 = indexInfo.sha1,
                        expectedSize = indexInfo.size,
                        label = "indexes/${indexInfo.id}.json"
                    )
                )
            }

            assetDownloader.downloadAll(
                entries = coreDownloads,
                phaseLabel = "Downloading ${detail.id} client & libraries",
                onProgress = onProgress
            ).onFailure { err ->
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_102,
                    message = "Client/library download or SHA-1 verification failed for ${detail.id}: ${err.message}",
                    cause = err
                )
            }

            // Parse Asset Index JSON and download ALL missing/corrupted asset objects (bounded max 4 workers)
            val parsedAssets = assetIndexFile?.let { file ->
                if (file.exists()) runCatching { assetIndexAdapter.fromJson(file.readText()) }.getOrNull()
                else null
            }
            if (parsedAssets != null && parsedAssets.objects.isNotEmpty()) {
                val objectsDir = assetsObjectsDir()
                val rawObjects = parsedAssets.objects.entries
                val selectedObjects = if (assetObjectLimit > 0) rawObjects.take(assetObjectLimit) else rawObjects
                val assetEntries = selectedObjects
                    .filter { (_, obj) -> obj.hash.length >= 2 }
                    .map { (logicalPath, obj) ->
                        val prefix = obj.hash.take(2)
                        DownloadEntry(
                            url = obj.downloadUrl,
                            destination = File(objectsDir, "$prefix/${obj.hash}"),
                            expectedSha1 = obj.hash,
                            expectedSize = obj.size,
                            label = logicalPath.substringAfterLast('/')
                        )
                    }
                assetDownloader.downloadAll(
                    entries = assetEntries,
                    phaseLabel = "Downloading ${detail.id} assets (${assetEntries.size})",
                    onProgress = onProgress
                ).onFailure { err ->
                    throw LauncherModuleException(
                        errorCode = ErrorCode.ERR_102,
                        message = "Asset download or SHA-1 verification failed for ${detail.id}: ${err.message}",
                        cause = err
                    )
                }
            }

            // Pre-flight runtime check -> prepare Virtual Windows Env (Mojo Style) or Pojav JRE & GL4ES
            var runtimeFetchError: String? = null
            var runtimeErrorCode: ErrorCode? = null

            if (executionBackend == ExecutionBackend.VIRTUAL_WINDOWS_MOJO) {
                val winEnvManager = VirtualWinEnvManager(context)
                val initialWinStatus = winEnvManager.inspectStatus()
                if (!initialWinStatus.isReady) {
                    val bridgeCallback: (DownloadProgress) -> Unit = { progressState ->
                        assetDownloader.publishStatus(progressState, onProgress)
                    }
                    bridgeCallback(
                        DownloadProgress(
                            isDownloading = true,
                            currentFileName = "virtual_win_env",
                            completedFiles = 0,
                            totalFiles = 2,
                            statusMessage = "Preparing Virtual Windows Env (Wine + Box64)..."
                        )
                    )
                    winEnvManager.ensureEnvironmentInstalled(onProgress = bridgeCallback)
                        .onFailure { err ->
                            runtimeFetchError = err.message
                                ?: "Failed to prepare Virtual Windows Environment (Wine + Box64)"
                            val errCode = (err as? LauncherModuleException)?.errorCode
                                ?: ErrorCode.ERR_601
                            runtimeErrorCode = errCode
                            assetDownloader.publishStatus(
                                DownloadProgress(
                                    isDownloading = false,
                                    statusMessage = "[${errCode.code}] Virtual Win Env notice: $runtimeFetchError"
                                ),
                                onProgress
                            )
                        }
                        .onSuccess { status ->
                            assetDownloader.publishStatus(
                                DownloadProgress(
                                    isDownloading = false,
                                    completedFiles = 2,
                                    totalFiles = 2,
                                    downloadedBytes = 1L,
                                    totalBytes = 1L,
                                    statusMessage = status.summaryLabel
                                ),
                                onProgress
                            )
                        }
                } else {
                    winEnvManager.prepareHeadlessWinePrefix(
                        initialWinStatus.rootDir,
                        initialWinStatus.winePrefixDir
                    )
                }
            } else {
                val preCheck = runtimeManager.verifyPreLaunchEnvironment(requiredRuntime)
                val missingJreOrNatives = !runtimeManager.isRuntimeExtracted(requiredRuntime) ||
                    runtimeManager.findJvmLibrary(requiredRuntime) == null ||
                    runtimeManager.findJavaBinary(requiredRuntime) == null ||
                    preCheck.missingNativeLibs.isNotEmpty()

                if (missingJreOrNatives) {
                    val bridgeCallback: (DownloadProgress) -> Unit = { progressState ->
                        assetDownloader.publishStatus(progressState, onProgress)
                    }
                    bridgeCallback(
                        DownloadProgress(
                            isDownloading = true,
                            currentFileName = requiredRuntime.directoryName,
                            completedFiles = 0,
                            totalFiles = 2,
                            statusMessage = "Fetching PojavLauncher Runtime & GL4ES..."
                        )
                    )
                    val fetchResult = runtimeManager.ensureRuntimeAndNativesInstalled(
                        runtime = requiredRuntime,
                        httpClient = httpClient,
                        assetDownloader = assetDownloader,
                        onProgress = bridgeCallback
                    )
                    fetchResult.onFailure { err ->
                        runtimeFetchError = err.message ?: "Failed to fetch PojavLauncher Runtime & GL4ES"
                        runtimeErrorCode = if (preCheck.is32BitDevice && requiredRuntime != JvmRuntime.JAVA_8) {
                            ErrorCode.ERR_202
                        } else {
                            ErrorCode.ERR_201
                        }
                        assetDownloader.publishStatus(
                            DownloadProgress(
                                isDownloading = false,
                                statusMessage = "[${runtimeErrorCode?.code}] Runtime fetch notice: $runtimeFetchError"
                            ),
                            onProgress
                        )
                    }.onSuccess { result ->
                        if (!result.compatibilityNotice.isNullOrBlank()) {
                            runtimeFetchError = result.compatibilityNotice
                            runtimeErrorCode = ErrorCode.ERR_202
                        }
                        assetDownloader.publishStatus(
                            DownloadProgress(
                                isDownloading = false,
                                completedFiles = 2,
                                totalFiles = 2,
                                downloadedBytes = 1L,
                                totalBytes = 1L,
                                statusMessage = result.compatibilityNotice ?: "PojavLauncher Runtime & GL4ES ready"
                            ),
                            onProgress
                        )
                    }
                } else if (preCheck.is32BitDevice && requiredRuntime != JvmRuntime.JAVA_8) {
                    runtimeErrorCode = ErrorCode.ERR_202
                    runtimeFetchError = preCheck.compatibilityNotice
                }
            }

            InstalledVersionPackage(
                detail = detail,
                clientJar = clientJar,
                libraries = libraryFiles,
                assetsDir = assetsDir(),
                assetIndexId = assetIndexId,
                requiredRuntime = requiredRuntime,
                runtimeFetchError = runtimeFetchError,
                runtimeErrorCode = runtimeErrorCode
            )
        }
    }

    /**
     * Filters out Windows and macOS desktop-only libraries/natives, preserving
     * cross-platform Java JARs and Linux-compatible Maven libraries.
     */
    fun resolveCrossPlatformLibraries(detail: VersionDetail): List<DownloadArtifact> {
        val result = mutableListOf<DownloadArtifact>()
        val seenPaths = HashSet<String>()
        for (lib in detail.libraries) {
            if (!isLibraryAllowedOnAndroid(lib)) continue
            val artifact = resolveLibraryArtifact(lib) ?: continue
            val pathKey = artifact.path.orEmpty()
            if (artifact.url.isNotBlank() &&
                !isDesktopNativeName(lib.name, artifact.path) &&
                (pathKey.isEmpty() || seenPaths.add(pathKey))
            ) {
                result.add(artifact)
            }
        }
        return result
    }

    companion object {
        const val LIBRARIES_MAVEN_BASE = "https://libraries.minecraft.net/"

        private val sharedMoshi: Moshi by lazy {
            Moshi.Builder()
                .add(VersionArgItemAdapter())
                .build()
        }
        private val sharedDetailAdapter by lazy {
            sharedMoshi.adapter(VersionDetail::class.java)
        }

        fun resolveMinecraftDir(context: Context): File {
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            return File(base, ".minecraft").apply { mkdirs() }
        }

        fun isVersionInstalled(mcDir: File, versionId: String): Boolean {
            var currentId: String? = versionId
            val visited = HashSet<String>()
            while (!currentId.isNullOrBlank() && visited.add(currentId) && visited.size <= 6) {
                val dir = File(mcDir, "versions/$currentId")
                val json = File(dir, "$currentId.json")
                if (!json.exists() || json.length() == 0L) return false
                val jar = File(dir, "$currentId.jar")
                if (jar.exists() && jar.length() > 0L) return true
                val detail = runCatching { sharedDetailAdapter.fromJson(json.readText()) }.getOrNull()
                    ?: return false
                currentId = detail.inheritsFrom?.trim()?.takeIf { it.isNotBlank() }
            }
            return false
        }

        fun resolveClientJar(mcDir: File, detail: VersionDetail): File {
            val directJar = File(mcDir, "versions/${detail.id}/${detail.id}.jar")
            if (directJar.exists() && directJar.length() > 0L) {
                return directJar
            }
            var currentId = detail.inheritsFrom?.trim()?.takeIf { it.isNotBlank() }
            var lastParentId = currentId
            val visited = hashSetOf(detail.id)
            while (!currentId.isNullOrBlank() && visited.add(currentId) && visited.size <= 6) {
                lastParentId = currentId
                val candidateJar = File(mcDir, "versions/$currentId/$currentId.jar")
                if (candidateJar.exists() && candidateJar.length() > 0L) {
                    return candidateJar
                }
                val parentJson = File(mcDir, "versions/$currentId/$currentId.json")
                if (!parentJson.exists()) break
                val parentDetail = runCatching { sharedDetailAdapter.fromJson(parentJson.readText()) }.getOrNull()
                    ?: break
                currentId = parentDetail.inheritsFrom?.trim()?.takeIf { it.isNotBlank() }
            }
            return if (!lastParentId.isNullOrBlank()) {
                File(mcDir, "versions/$lastParentId/$lastParentId.jar")
            } else {
                directJar
            }
        }

        fun resolveMergedVersionDetail(
            mcDir: File,
            detail: VersionDetail,
            visited: MutableSet<String> = linkedSetOf()
        ): VersionDetail {
            val parentId = detail.inheritsFrom?.trim()?.takeIf { it.isNotBlank() }
            if (parentId == null || !visited.add(detail.id)) {
                return detail
            }
            val parentJson = File(mcDir, "versions/$parentId/$parentId.json")
            if (!parentJson.exists() || parentJson.length() == 0L) {
                return detail
            }
            val rawParent = runCatching { sharedDetailAdapter.fromJson(parentJson.readText()) }.getOrNull()
                ?: return detail
            val resolvedParent = resolveMergedVersionDetail(mcDir, rawParent, visited)
            return mergeVersionDetails(parent = resolvedParent, child = detail)
        }

        fun mergeVersionDetails(parent: VersionDetail, child: VersionDetail): VersionDetail {
            val mergedLibraries = mergeLibraries(child = child.libraries, parent = parent.libraries)
            val parentArgs = parent.arguments
            val childArgs = child.arguments
            val mergedArguments = if (parentArgs != null || childArgs != null) {
                com.example.data.model.VersionArguments(
                    game = parentArgs?.game.orEmpty() + childArgs?.game.orEmpty(),
                    jvm = parentArgs?.jvm.orEmpty() + childArgs?.jvm.orEmpty()
                )
            } else {
                null
            }
            return VersionDetail(
                id = child.id,
                type = child.type.ifBlank { parent.type },
                inheritsFrom = child.inheritsFrom,
                mainClass = child.mainClass.ifBlank { parent.mainClass },
                assets = child.assets ?: parent.assets,
                assetIndex = child.assetIndex ?: parent.assetIndex,
                downloads = child.downloads ?: parent.downloads,
                javaVersion = child.javaVersion ?: parent.javaVersion,
                libraries = mergedLibraries,
                minecraftArguments = child.minecraftArguments ?: parent.minecraftArguments,
                arguments = mergedArguments,
                minimumLauncherVersion = child.minimumLauncherVersion ?: parent.minimumLauncherVersion,
                releaseTime = child.releaseTime ?: parent.releaseTime
            )
        }

        private fun mergeLibraries(
            child: List<LibraryEntry>,
            parent: List<LibraryEntry>
        ): List<LibraryEntry> {
            val merged = mutableListOf<LibraryEntry>()
            val seenCoords = HashSet<String>()
            fun addUnique(lib: LibraryEntry) {
                val key = libraryConflictKey(lib.name)
                if (seenCoords.add(key)) {
                    merged.add(lib)
                }
            }
            child.forEach(::addUnique)
            parent.forEach(::addUnique)
            return merged
        }

        private fun libraryConflictKey(coord: String): String {
            val clean = coord.trim().substringBefore('@')
            val parts = clean.split(':')
            if (parts.size < 2) return clean.lowercase()
            val group = parts[0].lowercase()
            val artifact = parts[1].lowercase()
            val classifier = parts.getOrNull(3)?.lowercase().orEmpty()
            return "$group:$artifact:$classifier"
        }

        fun isLibraryAllowedOnAndroid(lib: LibraryEntry): Boolean {
            val rules = lib.rules ?: return true
            var allowed = false
            for (rule in rules) {
                val osName = rule.os?.name?.lowercase()
                val applies = osName == null || osName == "linux"
                if (applies) {
                    allowed = rule.action == "allow"
                }
            }
            return allowed
        }

        fun resolveLibraryArtifact(lib: LibraryEntry): DownloadArtifact? {
            lib.downloads?.artifact?.let { return it }
            val mavenPath = mavenPathFromCoordinate(lib.name) ?: return null
            val baseUrl = (lib.url?.takeIf { it.isNotBlank() } ?: LIBRARIES_MAVEN_BASE).let {
                if (it.endsWith("/")) it else "$it/"
            }
            return DownloadArtifact(
                path = mavenPath,
                sha1 = "",
                size = 0L,
                url = "$baseUrl$mavenPath"
            )
        }

        fun mavenPathFromCoordinate(coord: String): String? {
            val clean = coord.trim()
            if (clean.isEmpty()) return null
            val atSplit = clean.split('@')
            val ext = atSplit.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "jar"
            val parts = atSplit[0].split(':')
            if (parts.size < 3) return null
            val groupPath = parts[0].replace('.', '/')
            val artifact = parts[1]
            val version = parts[2]
            val classifier = parts.getOrNull(3)?.takeIf { it.isNotBlank() }
            val jarName = if (classifier != null) {
                "$artifact-$version-$classifier.$ext"
            } else {
                "$artifact-$version.$ext"
            }
            return "$groupPath/$artifact/$version/$jarName"
        }

        private fun isDesktopNativeName(mavenCoord: String, path: String?): Boolean {
            val target = "${mavenCoord.lowercase()} ${path.orEmpty().lowercase()}"
            return target.contains("natives-windows") ||
                target.contains("natives-macos") ||
                target.contains("natives-osx")
        }
    }
}
