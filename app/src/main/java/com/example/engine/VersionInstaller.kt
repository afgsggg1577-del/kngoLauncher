package com.example.engine

import android.content.Context
import com.example.ErrorCode
import com.example.LauncherModuleException
import com.example.data.model.AssetIndexFile
import com.example.data.model.DownloadArtifact
import com.example.data.model.DownloadProgress
import com.example.data.model.JvmRuntime
import com.example.data.model.LibraryEntry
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
 * - Downloads and parses `<version>.json` from a `VersionEntry` URL in `version_manifest_v2.json`.
 * - Filters out desktop-only Windows/macOS libraries and keeps Android/Linux-compatible JARs.
 * - Coordinates `AssetDownloader` for client JAR, libraries, asset index, resource objects,
 *   and automatic `PojavLauncherTeam` JRE + GL4ES/LWJGL native library provisioning.
 */
class VersionInstaller(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val moshi: Moshi,
    private val assetDownloader: AssetDownloader = AssetDownloader(httpClient),
    private val runtimeManager: JavaRuntimeManager = JavaRuntimeManager(context)
) {
    private val detailAdapter = moshi.adapter(VersionDetail::class.java)
    private val assetIndexAdapter = moshi.adapter(AssetIndexFile::class.java)

    val progress: StateFlow<DownloadProgress> = assetDownloader.progress

    fun instanceDir(versionId: String): File =
        File(context.filesDir, "instances/$versionId").apply { mkdirs() }

    fun librariesDir(): File =
        File(context.filesDir, "libraries").apply { mkdirs() }

    fun assetsDir(): File =
        File(context.filesDir, "assets").apply { mkdirs() }

    fun assetsIndexesDir(): File =
        File(assetsDir(), "indexes").apply { mkdirs() }

    fun assetsObjectsDir(): File =
        File(assetsDir(), "objects").apply { mkdirs() }

    fun isVersionInstalled(versionId: String): Boolean {
        val dir = File(context.filesDir, "instances/$versionId")
        val jar = File(dir, "$versionId.jar")
        val json = File(dir, "$versionId.json")
        return jar.exists() && jar.length() > 0L && json.exists()
    }

    suspend fun fetchAndParseVersionJson(entry: VersionEntry): VersionDetail =
        withContext(Dispatchers.IO) {
            val localJson = File(instanceDir(entry.id), "${entry.id}.json")
            if (localJson.exists() && localJson.length() > 0L) {
                runCatching { detailAdapter.fromJson(localJson.readText()) }
                    .getOrNull()
                    ?.let { return@withContext it }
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
                localJson.writeText(body)
                detail
            }
        }

    /**
     * Installs all required artifacts for [entry] and checks/fetches the compatible
     * PojavLauncher JRE + GL4ES/LWJGL native libraries if missing locally.
     */
    suspend fun installVersion(
        entry: VersionEntry,
        assetObjectLimit: Int = 0,
        runtimeOverride: JvmRuntime? = null,
        onProgress: ((DownloadProgress) -> Unit)? = null
    ): Result<InstalledVersionPackage> = withContext(Dispatchers.IO) {
        runCatching {
            val detail = try {
                fetchAndParseVersionJson(entry)
            } catch (e: Throwable) {
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_101,
                    message = "Failed to fetch or parse ${entry.id}.json: ${e.message}",
                    cause = e
                )
            }
            val requiredRuntime = runtimeOverride ?: JavaRuntimeManager.selectRuntimeForVersion(
                versionId = detail.id,
                versionType = detail.type,
                manifestJavaMajor = detail.javaVersion?.majorVersion
            )

            val coreDownloads = mutableListOf<DownloadEntry>()
            val clientJar = File(instanceDir(detail.id), "${detail.id}.jar")
            val clientArtifact = detail.downloads?.client
                ?: throw IOException("Version ${detail.id} missing downloads.client")

            coreDownloads.add(
                DownloadEntry(
                    url = clientArtifact.url,
                    destination = clientJar,
                    expectedSha1 = clientArtifact.sha1,
                    expectedSize = clientArtifact.size,
                    label = "${detail.id}.jar"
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

            // Parse Asset Index JSON and download missing asset objects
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
                    phaseLabel = "Verifying ${detail.id} assets (${assetEntries.size})",
                    onProgress = onProgress
                ).onFailure { err ->
                    throw LauncherModuleException(
                        errorCode = ErrorCode.ERR_102,
                        message = "Asset download or SHA-1 verification failed for ${detail.id}: ${err.message}",
                        cause = err
                    )
                }
            }

            // Pre-flight JRE & PojavLauncher natives check -> auto-fetch if missing locally
            var runtimeFetchError: String? = null
            var runtimeErrorCode: ErrorCode? = null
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
     * cross-platform Java JARs and Linux-compatible libraries.
     */
    fun resolveCrossPlatformLibraries(detail: VersionDetail): List<DownloadArtifact> {
        val result = mutableListOf<DownloadArtifact>()
        for (lib in detail.libraries) {
            if (!isLibraryAllowedOnAndroid(lib)) continue
            val artifact = lib.downloads?.artifact
            if (artifact != null &&
                artifact.url.isNotBlank() &&
                !isDesktopNativeName(lib.name, artifact.path)
            ) {
                result.add(artifact)
            }
        }
        return result
    }

    private fun isLibraryAllowedOnAndroid(lib: LibraryEntry): Boolean {
        val rules = lib.rules ?: return true
        var allowed = false
        for (rule in rules) {
            val osName = rule.os?.name
            val applies = osName == null || osName == "linux"
            if (applies) {
                allowed = rule.action == "allow"
            }
        }
        return allowed
    }

    private fun isDesktopNativeName(mavenCoord: String, path: String?): Boolean {
        val target = "${mavenCoord.lowercase()} ${path.orEmpty().lowercase()}"
        return target.contains("natives-windows") ||
            target.contains("natives-macos") ||
            target.contains("natives-osx")
    }
}
