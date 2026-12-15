package com.example.engine

import android.content.Context
import com.example.ErrorCode
import com.example.LauncherModuleException
import com.example.data.model.VersionArgItemAdapter
import com.example.data.model.VersionDetail
import com.example.data.remote.MojangRepository
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

@JsonClass(generateAdapter = true)
data class FabricGameVersion(
    val version: String,
    val stable: Boolean = false
)

@JsonClass(generateAdapter = true)
internal data class FabricLoaderInfoDto(
    val version: String = "",
    val stable: Boolean = false
)

@JsonClass(generateAdapter = true)
internal data class FabricIntermediaryDto(
    val version: String = ""
)

@JsonClass(generateAdapter = true)
internal data class FabricLoaderEntryDto(
    val loader: FabricLoaderInfoDto? = null,
    val intermediary: FabricIntermediaryDto? = null
)

data class FabricLoaderBuild(
    val loaderVersion: String,
    val stable: Boolean,
    val intermediaryVersion: String
)

data class FabricInstallResult(
    val profileId: String,
    val gameVersion: String,
    val loaderVersion: String,
    val profileJsonFile: File,
    val downloadedLibrariesCount: Int
)

/**
 * Official Fabric Meta API Auto-Installer for kngoLauncher v3.1-beta.
 *
 * - Queries `https://meta.fabricmc.net/v2/versions/game` and
 *   `https://meta.fabricmc.net/v2/versions/loader/<gameVersion>` via `HttpURLConnection`.
 * - Downloads the profile JSON from
 *   `https://meta.fabricmc.net/v2/versions/loader/<gameVersion>/<loaderVersion>/profile/json`
 *   into `<minecraftDir>/versions/fabric-loader-<loaderVersion>-<gameVersion>/`.
 * - Resolves `"inheritsFrom"` parent vanilla JSON and downloads all Fabric Maven libraries
 *   (`https://maven.fabricmc.net/`) via [AssetDownloader].
 */
object FabricInstaller {

    const val FABRIC_GAME_VERSIONS_URL = "https://meta.fabricmc.net/v2/versions/game"
    const val FABRIC_LOADER_API_BASE = "https://meta.fabricmc.net/v2/versions/loader"
    const val FABRIC_MAVEN_URL = "https://maven.fabricmc.net/"
    private const val USER_AGENT = "kngoLauncher-v3.1"
    private const val MAX_REDIRECTS = 6

    private val moshi: Moshi by lazy {
        Moshi.Builder()
            .add(VersionArgItemAdapter())
            .build()
    }
    private val detailAdapter by lazy { moshi.adapter(VersionDetail::class.java) }
    private val gameVersionListAdapter by lazy {
        val type = Types.newParameterizedType(List::class.java, FabricGameVersion::class.java)
        moshi.adapter<List<FabricGameVersion>>(type)
    }
    private val loaderEntryListAdapter by lazy {
        val type = Types.newParameterizedType(List::class.java, FabricLoaderEntryDto::class.java)
        moshi.adapter<List<FabricLoaderEntryDto>>(type)
    }

    fun loaderVersionsUrl(gameVersion: String): String =
        "$FABRIC_LOADER_API_BASE/$gameVersion"

    fun profileJsonUrl(gameVersion: String, loaderVersion: String): String =
        "$FABRIC_LOADER_API_BASE/$gameVersion/$loaderVersion/profile/json"

    fun profileId(gameVersion: String, loaderVersion: String): String =
        "fabric-loader-$loaderVersion-$gameVersion"

    fun parseGameVersionsJson(json: String, stableOnly: Boolean = false): List<FabricGameVersion> {
        val parsed = runCatching { gameVersionListAdapter.fromJson(json) }.getOrNull().orEmpty()
        return parsed.mapNotNull { entry ->
            val version = entry.version.trim()
            if (version.isEmpty()) return@mapNotNull null
            if (stableOnly && !entry.stable) return@mapNotNull null
            FabricGameVersion(version = version, stable = entry.stable)
        }
    }

    fun parseLoaderBuildsJson(json: String): List<FabricLoaderBuild> {
        val parsed = runCatching { loaderEntryListAdapter.fromJson(json) }.getOrNull().orEmpty()
        return parsed.mapNotNull { entry ->
            val loader = entry.loader ?: return@mapNotNull null
            val loaderVersion = loader.version.trim()
            if (loaderVersion.isEmpty()) return@mapNotNull null
            FabricLoaderBuild(
                loaderVersion = loaderVersion,
                stable = loader.stable,
                intermediaryVersion = entry.intermediary?.version.orEmpty()
            )
        }
    }

    suspend fun fetchSupportedGameVersions(
        stableOnly: Boolean = true
    ): Result<List<FabricGameVersion>> = withContext(Dispatchers.IO) {
        runCatching {
            val body = httpGetText(FABRIC_GAME_VERSIONS_URL)
            val parsed = parseGameVersionsJson(body, stableOnly = stableOnly)
            if (parsed.isEmpty()) {
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_501,
                    message = "Fabric Meta API returned no supported Minecraft versions."
                )
            }
            parsed
        }.recoverCatching { err ->
            if (err is LauncherModuleException) throw err
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Failed to fetch Fabric supported game versions: ${err.message}",
                cause = err
            )
        }
    }

    suspend fun fetchLoaderBuilds(gameVersion: String): Result<List<FabricLoaderBuild>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = loaderVersionsUrl(gameVersion.trim())
                val body = httpGetText(url)
                val builds = parseLoaderBuildsJson(body)
                if (builds.isEmpty()) {
                    throw LauncherModuleException(
                        errorCode = ErrorCode.ERR_501,
                        message = "No Fabric Loader builds found for Minecraft $gameVersion."
                    )
                }
                builds
            }.recoverCatching { err ->
                if (err is LauncherModuleException) throw err
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_501,
                    message = "Failed to fetch Fabric Loader builds for $gameVersion: ${err.message}",
                    cause = err
                )
            }
        }

    suspend fun installFabricProfile(
        context: Context,
        gameVersion: String,
        loaderVersion: String,
        httpClient: OkHttpClient,
        onStatus: ((String) -> Unit)? = null
    ): Result<FabricInstallResult> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanGame = gameVersion.trim()
            val cleanLoader = loaderVersion.trim()
            if (cleanGame.isEmpty() || cleanLoader.isEmpty()) {
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_501,
                    message = "Minecraft version and Fabric Loader version must not be empty."
                )
            }

            onStatus?.invoke("Fetching Fabric profile JSON ($cleanLoader for $cleanGame)...")
            val profileUrl = profileJsonUrl(cleanGame, cleanLoader)
            val profileJsonText = httpGetText(profileUrl)
            val parsedDetail = detailAdapter.fromJson(profileJsonText)
                ?: throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_501,
                    message = "Invalid Fabric profile JSON returned from $profileUrl"
                )

            val resolvedId = parsedDetail.id.ifBlank { profileId(cleanGame, cleanLoader) }
            val mcDir = VersionInstaller.resolveMinecraftDir(context)
            val versionDir = File(mcDir, "versions/$resolvedId").apply { mkdirs() }
            val profileFile = File(versionDir, "$resolvedId.json")
            profileFile.writeText(profileJsonText)

            val downloader = AssetDownloader(httpClient)
            val installer = VersionInstaller(context, httpClient, moshi, downloader)

            onStatus?.invoke("Ensuring parent Minecraft $cleanGame manifest...")
            val (mergedDetail, _) = installer.resolveWithParentInheritance(parsedDetail)

            val fabricLibArtifacts = installer.resolveCrossPlatformLibraries(
                parsedDetail.copy(libraries = parsedDetail.libraries)
            )
            val libRoot = File(mcDir, "libraries").apply { mkdirs() }
            val downloadEntries = fabricLibArtifacts.mapIndexed { idx, artifact ->
                val relPath = (artifact.path ?: "fabric_$idx.jar").trimStart('/')
                DownloadEntry(
                    url = artifact.url,
                    destination = File(libRoot, relPath),
                    expectedSha1 = artifact.sha1.takeIf { it.isNotBlank() },
                    expectedSize = artifact.size,
                    label = relPath.substringAfterLast('/')
                )
            }

            if (downloadEntries.isNotEmpty()) {
                onStatus?.invoke("Downloading ${downloadEntries.size} Fabric libraries...")
                downloader.downloadAll(
                    entries = downloadEntries,
                    phaseLabel = "Downloading Fabric $cleanLoader libraries"
                ).onFailure { err ->
                    throw LauncherModuleException(
                        errorCode = ErrorCode.ERR_501,
                        message = "Failed to download Fabric libraries for $resolvedId: ${err.message}",
                        cause = err
                    )
                }
            }

            // Also ensure parent vanilla client JAR is ready if missing
            val clientJar = VersionInstaller.resolveClientJar(mcDir, mergedDetail)
            if (!clientJar.exists() || clientJar.length() == 0L) {
                val clientArtifact = mergedDetail.downloads?.client
                if (clientArtifact != null) {
                    onStatus?.invoke("Downloading base Minecraft $cleanGame client JAR...")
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
                        phaseLabel = "Downloading base $cleanGame client"
                    ).onFailure { err ->
                        throw LauncherModuleException(
                            errorCode = ErrorCode.ERR_501,
                            message = "Failed to download base Minecraft $cleanGame client JAR: ${err.message}",
                            cause = err
                        )
                    }
                } else {
                    val repo = MojangRepository(context, httpClient, moshi)
                    val entry = repo.fetchVersionManifest(false).versions.firstOrNull { it.id == cleanGame }
                    if (entry != null) {
                        installer.fetchAndParseVersionJson(entry)
                    }
                }
            }

            onStatus?.invoke("Fabric $resolvedId installed!")
            FabricInstallResult(
                profileId = resolvedId,
                gameVersion = cleanGame,
                loaderVersion = cleanLoader,
                profileJsonFile = profileFile,
                downloadedLibrariesCount = downloadEntries.size
            )
        }.recoverCatching { err ->
            if (err is LauncherModuleException) throw err
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Fabric installation failed: ${err.message ?: err::class.java.simpleName}",
                cause = err
            )
        }
    }

    internal fun httpGetText(initialUrl: String): String {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 25_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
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
                        throw IOException("Too many HTTP redirects (> $MAX_REDIRECTS) for $initialUrl")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code !in 200..299) {
                    throw IOException("HTTP $code from $currentUrl")
                }
                return BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }
    }
}
