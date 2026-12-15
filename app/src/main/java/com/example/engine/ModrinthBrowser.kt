package com.example.engine

import android.content.Context
import com.example.ErrorCode
import com.example.LauncherModuleException
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

@JsonClass(generateAdapter = true)
data class ModrinthSearchResponseDto(
    val hits: List<ModrinthHitDto> = emptyList(),
    val offset: Int = 0,
    val limit: Int = 20,
    val total_hits: Int = 0
)

@JsonClass(generateAdapter = true)
data class ModrinthHitDto(
    val project_id: String = "",
    val slug: String = "",
    val author: String = "",
    val title: String = "",
    val description: String = "",
    val downloads: Long = 0L,
    val categories: List<String> = emptyList(),
    val versions: List<String> = emptyList()
)

@JsonClass(generateAdapter = true)
data class ModrinthProjectVersionDto(
    val id: String = "",
    val name: String = "",
    val version_number: String = "",
    val version_type: String = "release",
    val game_versions: List<String> = emptyList(),
    val loaders: List<String> = emptyList(),
    val files: List<ModrinthVersionFileDto> = emptyList()
)

@JsonClass(generateAdapter = true)
data class ModrinthVersionFileDto(
    val hashes: ModrinthFileHashesDto? = null,
    val url: String = "",
    val filename: String = "",
    val primary: Boolean = false,
    val size: Long = 0L
)

@JsonClass(generateAdapter = true)
data class ModrinthFileHashesDto(
    val sha1: String? = null,
    val sha512: String? = null
)

data class ModrinthModItem(
    val projectId: String,
    val slug: String,
    val title: String,
    val author: String,
    val description: String,
    val downloads: Long
)

data class ModrinthSearchPage(
    val items: List<ModrinthModItem>,
    val offset: Int,
    val limit: Int,
    val totalHits: Int
) {
    val nextOffset: Int get() = offset + items.size
    val hasMore: Boolean get() = items.isNotEmpty() && nextOffset < totalHits
}

data class ModrinthInstallResult(
    val projectId: String,
    val versionNumber: String,
    val file: File,
    val sha1Verified: Boolean
)

/**
 * Lightweight, zero-bloat Modrinth v2 REST API client for kngoLauncher v3.1-beta.
 *
 * - Uses `HttpURLConnection` on `Dispatchers.IO` with `User-Agent: kngoLauncher/3.1-beta`.
 * - No high-res icon fetching or image caches (keeps launcher RAM strictly under 45MB).
 * - Streams `.jar` downloads directly into `<minecraftDir>/mods/` with SHA-1 and ZIP PK checks.
 */
object ModrinthBrowser {

    const val API_BASE = "https://api.modrinth.com/v2"
    const val USER_AGENT = "kngoLauncher/3.1-beta"
    const val PAGE_LIMIT = 20
    private const val INDEX_FILE_NAME = ".kngo_modrinth_index.json"
    private const val STREAM_BUFFER_BYTES = 16 * 1024
    private const val MAX_REDIRECTS = 6

    private val moshi: Moshi by lazy { Moshi.Builder().build() }
    private val searchAdapter by lazy { moshi.adapter(ModrinthSearchResponseDto::class.java) }
    private val versionListAdapter by lazy {
        val type = Types.newParameterizedType(List::class.java, ModrinthProjectVersionDto::class.java)
        moshi.adapter<List<ModrinthProjectVersionDto>>(type)
    }
    private val installedMapAdapter by lazy {
        val type = Types.newParameterizedType(
            Map::class.java,
            String::class.java,
            String::class.java
        )
        moshi.adapter<Map<String, String>>(type)
    }

    fun normalizeLoaderFilter(loader: String?): String? {
        val clean = loader?.trim()?.lowercase(Locale.US) ?: return null
        return when (clean) {
            "fabric", "forge" -> clean
            else -> null
        }
    }

    fun buildSearchFacetsJson(mcVersion: String?, loader: String?): String {
        val groups = mutableListOf("[\"project_type:mod\"]")
        val normalizedLoader = normalizeLoaderFilter(loader)
        val cleanMc = mcVersion?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedLoader != null) {
            groups.add("[\"categories:${escapeJson(normalizedLoader)}\"]")
            if (cleanMc != null) {
                groups.add("[\"versions:${escapeJson(cleanMc)}\"]")
            }
        }
        return "[${groups.joinToString(",")}]"
    }

    fun buildSearchUrl(
        query: String,
        mcVersion: String?,
        loader: String?,
        offset: Int = 0,
        limit: Int = PAGE_LIMIT
    ): String {
        val cleanQuery = query.trim()
        val encodedQuery = URLEncoder.encode(cleanQuery, "UTF-8")
        val facetsJson = buildSearchFacetsJson(mcVersion = mcVersion, loader = loader)
        val encodedFacets = URLEncoder.encode(facetsJson, "UTF-8")
        val sortIndex = if (cleanQuery.isNotEmpty()) "relevance" else "downloads"
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, 50)
        return "$API_BASE/search?query=$encodedQuery&facets=$encodedFacets&offset=$safeOffset&limit=$safeLimit&index=$sortIndex"
    }

    fun buildProjectVersionsUrl(
        projectId: String,
        mcVersion: String?,
        loader: String?
    ): String {
        val encodedId = URLEncoder.encode(projectId.trim(), "UTF-8")
        val params = mutableListOf<String>()
        val normalizedLoader = normalizeLoaderFilter(loader)
        val cleanMc = mcVersion?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedLoader != null) {
            val encodedLoaders = URLEncoder.encode("[\"${escapeJson(normalizedLoader)}\"]", "UTF-8")
            params.add("loaders=$encodedLoaders")
        }
        if (cleanMc != null) {
            val encodedVersions = URLEncoder.encode("[\"${escapeJson(cleanMc)}\"]", "UTF-8")
            params.add("game_versions=$encodedVersions")
        }
        return if (params.isEmpty()) {
            "$API_BASE/project/$encodedId/version"
        } else {
            "$API_BASE/project/$encodedId/version?${params.joinToString("&")}"
        }
    }

    fun parseSearchResponse(json: String): ModrinthSearchPage {
        val dto = searchAdapter.fromJson(json)
            ?: throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Invalid JSON returned from Modrinth search API."
            )
        val items = dto.hits.mapNotNull { hit ->
            val id = hit.project_id.trim()
            val title = hit.title.trim()
            if (id.isEmpty() || title.isEmpty()) return@mapNotNull null
            ModrinthModItem(
                projectId = id,
                slug = hit.slug.trim(),
                title = title,
                author = hit.author.trim().ifEmpty { "Unknown" },
                description = hit.description.trim(),
                downloads = hit.downloads.coerceAtLeast(0L)
            )
        }
        return ModrinthSearchPage(
            items = items,
            offset = dto.offset.coerceAtLeast(0),
            limit = dto.limit.coerceAtLeast(1),
            totalHits = dto.total_hits.coerceAtLeast(items.size)
        )
    }

    fun selectCompatibleVersionAndJar(
        versionsJson: String,
        mcVersion: String?,
        loader: String?
    ): Pair<ModrinthProjectVersionDto, ModrinthVersionFileDto>? {
        val parsed = runCatching { versionListAdapter.fromJson(versionsJson) }.getOrNull().orEmpty()
        if (parsed.isEmpty()) return null

        val normalizedLoader = normalizeLoaderFilter(loader)
        val cleanMc = mcVersion?.trim()?.takeIf { it.isNotEmpty() }

        val candidates = parsed.filter { ver ->
            val loaderMatches = normalizedLoader == null ||
                ver.loaders.isEmpty() ||
                ver.loaders.any { it.equals(normalizedLoader, ignoreCase = true) }
            val mcMatches = cleanMc == null ||
                ver.game_versions.isEmpty() ||
                ver.game_versions.any { it.equals(cleanMc, ignoreCase = true) }
            val hasJar = ver.files.any { it.filename.lowercase(Locale.US).endsWith(".jar") && it.url.isNotBlank() }
            loaderMatches && mcMatches && hasJar
        }
        val pool = if (candidates.isNotEmpty()) candidates else parsed.filter { ver ->
            ver.files.any { it.filename.lowercase(Locale.US).endsWith(".jar") && it.url.isNotBlank() }
        }
        if (pool.isEmpty()) return null

        val chosenVersion = pool.firstOrNull { it.version_type.equals("release", ignoreCase = true) }
            ?: pool.first()
        val chosenFile = chosenVersion.files.firstOrNull {
            it.primary && it.filename.lowercase(Locale.US).endsWith(".jar") && it.url.isNotBlank()
        } ?: chosenVersion.files.first {
            it.filename.lowercase(Locale.US).endsWith(".jar") && it.url.isNotBlank()
        }
        return chosenVersion to chosenFile
    }

    suspend fun searchMods(
        query: String,
        mcVersion: String?,
        loader: String?,
        offset: Int = 0,
        limit: Int = PAGE_LIMIT
    ): Result<ModrinthSearchPage> = withContext(Dispatchers.IO) {
        runCatching {
            val url = buildSearchUrl(
                query = query,
                mcVersion = mcVersion,
                loader = loader,
                offset = offset,
                limit = limit
            )
            val body = httpGetText(url)
            parseSearchResponse(body)
        }.recoverCatching { err ->
            if (err is LauncherModuleException) throw err
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Modrinth search failed: ${err.message}",
                cause = err
            )
        }
    }

    suspend fun downloadAndInstallMod(
        context: Context,
        projectId: String,
        mcVersion: String?,
        loader: String?,
        onProgress: ((Int, String) -> Unit)? = null
    ): Result<ModrinthInstallResult> = withContext(Dispatchers.IO) {
        val modsDir = File(VersionInstaller.resolveMinecraftDir(context), "mods").apply { mkdirs() }
        downloadAndInstallModToDir(
            modsDir = modsDir,
            projectId = projectId,
            mcVersion = mcVersion,
            loader = loader,
            onProgress = onProgress
        )
    }

    suspend fun downloadAndInstallModToDir(
        modsDir: File,
        projectId: String,
        mcVersion: String?,
        loader: String?,
        onProgress: ((Int, String) -> Unit)? = null
    ): Result<ModrinthInstallResult> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanId = projectId.trim()
            if (cleanId.isEmpty()) {
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_501,
                    message = "Missing Modrinth project ID."
                )
            }

            onProgress?.invoke(5, "Resolving Modrinth version...")
            val versionsUrl = buildProjectVersionsUrl(
                projectId = cleanId,
                mcVersion = mcVersion,
                loader = loader
            )
            val versionsJson = httpGetText(versionsUrl)
            val (chosenVersion, chosenFile) = selectCompatibleVersionAndJar(
                versionsJson = versionsJson,
                mcVersion = mcVersion,
                loader = loader
            ) ?: throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = buildNoMatchMessage(cleanId, mcVersion, loader)
            )

            modsDir.mkdirs()
            val safeName = sanitizeJarFilename(chosenFile.filename, fallbackPrefix = cleanId)
            val destFile = resolveSafeChildFile(modsDir, safeName)
            val tempFile = resolveSafeChildFile(modsDir, "$safeName.tmp")

            onProgress?.invoke(12, "Downloading $safeName...")
            val downloadInfo = streamDownloadFile(
                url = chosenFile.url,
                tempDest = tempFile,
                expectedSize = chosenFile.size
            ) { pct ->
                val scaled = 12 + (pct * 84 / 100)
                onProgress?.invoke(scaled.coerceIn(12, 96), "Downloading $safeName ($pct%)")
            }

            val expectedSha1 = chosenFile.hashes?.sha1?.trim()?.lowercase(Locale.US)
            if (!expectedSha1.isNullOrEmpty() && !expectedSha1.equals(downloadInfo.sha1Hex, ignoreCase = true)) {
                tempFile.delete()
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_501,
                    message = "SHA-1 verification failed for $safeName (expected $expectedSha1, got ${downloadInfo.sha1Hex})."
                )
            }

            if (!downloadInfo.hasZipPkHeader) {
                tempFile.delete()
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_501,
                    message = "Downloaded file $safeName is not a valid Minecraft .jar archive."
                )
            }

            val disabledMirror = File(modsDir, "$safeName.disabled")
            if (disabledMirror.exists()) disabledMirror.delete()
            if (destFile.exists()) destFile.delete()
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }

            recordInstalledProject(modsDir, cleanId, safeName)
            onProgress?.invoke(100, "Installed $safeName")

            ModrinthInstallResult(
                projectId = cleanId,
                versionNumber = chosenVersion.version_number,
                file = destFile,
                sha1Verified = !expectedSha1.isNullOrEmpty()
            )
        }.recoverCatching { err ->
            if (err is LauncherModuleException) throw err
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Failed to install Modrinth mod: ${err.message}",
                cause = err
            )
        }
    }

    fun loadInstalledProjectIds(modsDir: File): Set<String> {
        val indexFile = File(modsDir, INDEX_FILE_NAME)
        if (!indexFile.exists() || !indexFile.isFile) return emptySet()
        val rawMap = runCatching { installedMapAdapter.fromJson(indexFile.readText()) }.getOrNull()
            ?: return emptySet()
        val activeIds = LinkedHashSet<String>()
        rawMap.forEach { (projectId, filename) ->
            val enabledFile = File(modsDir, filename)
            val disabledFile = File(modsDir, "$filename.disabled")
            if ((enabledFile.exists() && enabledFile.isFile) || (disabledFile.exists() && disabledFile.isFile)) {
                activeIds.add(projectId)
            }
        }
        return activeIds
    }

    fun recordInstalledProject(modsDir: File, projectId: String, filename: String) {
        runCatching {
            modsDir.mkdirs()
            val indexFile = File(modsDir, INDEX_FILE_NAME)
            val current = if (indexFile.exists()) {
                installedMapAdapter.fromJson(indexFile.readText())?.toMutableMap() ?: linkedMapOf()
            } else {
                linkedMapOf()
            }
            current[projectId] = filename
            indexFile.writeText(installedMapAdapter.toJson(current))
        }
    }

    fun formatDownloadCount(downloads: Long): String {
        return when {
            downloads >= 1_000_000L -> String.format(Locale.US, "%.1fM downloads", downloads / 1_000_000.0)
            downloads >= 1_000L -> String.format(Locale.US, "%.1fK downloads", downloads / 1_000.0)
            else -> "$downloads downloads"
        }
    }

    private fun buildNoMatchMessage(projectId: String, mcVersion: String?, loader: String?): String {
        val loaderLabel = normalizeLoaderFilter(loader)?.replaceFirstChar { it.uppercase() } ?: "compatible"
        val verLabel = mcVersion?.takeIf { it.isNotBlank() } ?: "selected version"
        return "No $loaderLabel .jar release found on Modrinth for '$projectId' ($verLabel)."
    }

    private fun sanitizeJarFilename(raw: String, fallbackPrefix: String): String {
        val leaf = raw
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[\\r\\n\\u0000]"), "")
            .trim()
            .ifBlank { "${fallbackPrefix}_${System.currentTimeMillis()}.jar" }
        val normalized = leaf.replace("..", "_")
        return if (normalized.lowercase(Locale.US).endsWith(".jar")) {
            normalized
        } else {
            "$normalized.jar"
        }
    }

    private fun resolveSafeChildFile(parentDir: File, childName: String): File {
        val canonicalParent = parentDir.canonicalFile
        val target = File(canonicalParent, childName).canonicalFile
        if (target.parentFile != canonicalParent) {
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Invalid mod filename path: $childName"
            )
        }
        return target
    }

    private data class StreamDownloadInfo(
        val bytesWritten: Long,
        val sha1Hex: String,
        val hasZipPkHeader: Boolean
    )

    private fun streamDownloadFile(
        url: String,
        tempDest: File,
        expectedSize: Long,
        onPercent: (Int) -> Unit
    ): StreamDownloadInfo {
        val conn = openConnectionFollowingRedirects(url, acceptHeader = "*/*")
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code downloading $url")
            }
            val totalSize = conn.contentLengthLong.takeIf { it > 0L } ?: expectedSize.coerceAtLeast(0L)
            val digest = MessageDigest.getInstance("SHA-1")
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var totalRead = 0L
            var header0 = -1
            var header1 = -1
            var lastReportedPct = -1

            BufferedInputStream(conn.inputStream, STREAM_BUFFER_BYTES).use { input ->
                FileOutputStream(tempDest).use { out ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (totalRead == 0L && read >= 2) {
                            header0 = buffer[0].toInt() and 0xFF
                            header1 = buffer[1].toInt() and 0xFF
                        }
                        out.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        totalRead += read
                        if (totalSize > 0L) {
                            val pct = ((totalRead * 100L) / totalSize).toInt().coerceIn(0, 100)
                            if (pct != lastReportedPct && (pct - lastReportedPct >= 4 || pct == 100)) {
                                lastReportedPct = pct
                                onPercent(pct)
                            }
                        }
                    }
                }
            }
            val sha1Hex = digest.digest().joinToString("") { "%02x".format(it) }
            return StreamDownloadInfo(
                bytesWritten = totalRead,
                sha1Hex = sha1Hex,
                hasZipPkHeader = totalRead >= 4L && header0 == 0x50 && header1 == 0x4B
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGetText(urlString: String): String {
        val conn = openConnectionFollowingRedirects(urlString, acceptHeader = "application/json")
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
            }.orEmpty()
            if (code !in 200..299) {
                throw IOException("HTTP $code from Modrinth API ($urlString): ${body.take(200)}")
            }
            return body
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnectionFollowingRedirects(
        startUrl: String,
        acceptHeader: String
    ): HttpURLConnection {
        var currentUrl = startUrl
        repeat(MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", acceptHeader)
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("HTTP $code redirect missing Location header for $currentUrl")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Too many HTTP redirects while contacting Modrinth ($startUrl)")
    }

    private fun escapeJson(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")
}
