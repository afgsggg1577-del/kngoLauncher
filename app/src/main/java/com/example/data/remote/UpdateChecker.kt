package com.example.data.remote

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdateInfo(
    val tagName: String,
    val normalizedVersion: String,
    val htmlUrl: String
)

data class LatestReleaseDetails(
    val tagName: String,
    val title: String,
    val changelog: String,
    val htmlUrl: String,
    val publishedDate: String,
    val isUpdateAvailable: Boolean
)

@JsonClass(generateAdapter = true)
internal data class UpdateReleaseDto(
    @Json(name = "tag_name") val tagName: String? = null,
    val name: String? = null,
    val body: String? = null,
    @Json(name = "html_url") val htmlUrl: String? = null,
    @Json(name = "published_at") val publishedAt: String? = null,
    val draft: Boolean = false
)

/**
 * Ultra-lightweight GitHub Releases update checker backed by `HttpURLConnection`
 * with a 5-second timeout and manual redirect handling so offline/slow connections fail silently.
 */
object UpdateChecker {

    const val RELEASES_API_URL = "https://api.github.com/repos/afgsggg1577-del/kngoLauncher/releases"
    const val RELEASES_FALLBACK_URL = "https://github.com/afgsggg1577-del/kngoLauncher/releases"
    const val DISCORD_INVITE_URL = "https://discord.gg/9y5AWAKRrt"
    private const val TIMEOUT_MS = 5_000
    private const val MAX_REDIRECTS = 5
    private const val USER_AGENT = "kngoLauncher-v3"
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    private val NUMERIC_PREFIX_REGEX = Regex("^(\\d+(?:\\.\\d+)*)(.*)$")

    private val moshi: Moshi by lazy { Moshi.Builder().build() }
    private val releasesListType = Types.newParameterizedType(List::class.java, UpdateReleaseDto::class.java)
    private val releasesAdapter by lazy { moshi.adapter<List<UpdateReleaseDto>>(releasesListType) }

    suspend fun checkForUpdate(currentVersionName: String): AppUpdateInfo? {
        val latest = fetchLatestReleaseDetails(currentVersionName) ?: return null
        if (!latest.isUpdateAvailable) return null
        return AppUpdateInfo(
            tagName = latest.tagName,
            normalizedVersion = normalizeVersion(latest.tagName),
            htmlUrl = latest.htmlUrl
        )
    }

    suspend fun fetchLatestReleaseDetails(currentVersionName: String): LatestReleaseDetails? =
        withContext(Dispatchers.IO) {
            var currentUrl = RELEASES_API_URL
            var activeConn: HttpURLConnection? = null
            try {
                for (hop in 0..MAX_REDIRECTS) {
                    val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        instanceFollowRedirects = false
                        connectTimeout = TIMEOUT_MS
                        readTimeout = TIMEOUT_MS
                        useCaches = false
                        setRequestProperty("User-Agent", USER_AGENT)
                        setRequestProperty("Accept", "application/vnd.github+json")
                    }
                    activeConn = conn

                    val statusCode = conn.responseCode
                    if (statusCode in REDIRECT_CODES) {
                        val location = conn.getHeaderField("Location")?.trim().orEmpty()
                        conn.disconnect()
                        activeConn = null
                        if (location.isBlank()) return@withContext null
                        currentUrl = URL(URL(currentUrl), location).toString()
                        continue
                    }

                    if (statusCode !in 200..299) {
                        return@withContext null
                    }

                    val jsonText = BufferedReader(InputStreamReader(conn.inputStream)).use { reader ->
                        reader.readText()
                    }
                    return@withContext parseLatestReleaseFromJson(jsonText, currentVersionName)
                }
                null
            } catch (_: Throwable) {
                null
            } finally {
                activeConn?.disconnect()
            }
        }

    fun parseLatestReleaseFromJson(jsonText: String, currentVersionName: String): LatestReleaseDetails? {
        return try {
            val releases = releasesAdapter.fromJson(jsonText) ?: return null
            val releaseObj = releases.firstOrNull { !it.draft } ?: return null

            val rawTag = releaseObj.tagName?.trim().orEmpty()
            if (rawTag.isBlank()) return null

            val title = releaseObj.name?.trim().orEmpty().ifBlank { rawTag }
            val changelog = releaseObj.body?.trim().orEmpty()
                .ifBlank { "No changelog notes published for $rawTag." }
            val htmlUrl = releaseObj.htmlUrl?.trim().orEmpty()
                .ifBlank { RELEASES_FALLBACK_URL }
            val publishedDate = releaseObj.publishedAt?.trim().orEmpty().take(10)

            LatestReleaseDetails(
                tagName = rawTag,
                title = title,
                changelog = changelog,
                htmlUrl = htmlUrl,
                publishedDate = publishedDate,
                isUpdateAvailable = isNewerVersion(rawTag, currentVersionName)
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun parseUpdateFromReleasesJson(jsonText: String, currentVersionName: String): AppUpdateInfo? {
        val latest = parseLatestReleaseFromJson(jsonText, currentVersionName) ?: return null
        if (!latest.isUpdateAvailable) return null
        return AppUpdateInfo(
            tagName = latest.tagName,
            normalizedVersion = normalizeVersion(latest.tagName),
            htmlUrl = latest.htmlUrl
        )
    }

    /**
     * Strips leading `"v"`, hyphens `"-"`, underscores `"_"`, and spaces, and converts to lowercase
     * (so `"v2.1beta"` and `"2.1-beta"` both normalize to `"2.1beta"`).
     */
    fun normalizeVersion(version: String): String =
        version.trim()
            .lowercase()
            .removePrefix("v")
            .replace("-", "")
            .replace("_", "")
            .replace(" ", "")

    fun isNewerVersion(remoteVersion: String, currentVersion: String): Boolean {
        val remoteNorm = normalizeVersion(remoteVersion)
        val currentNorm = normalizeVersion(currentVersion)
        if (remoteNorm.isBlank() || currentNorm.isBlank()) return false
        if (remoteNorm == currentNorm) return false

        val (remoteBase, remoteSuffix) = extractNumericPrefixAndSuffix(remoteNorm)
        val (currentBase, currentSuffix) = extractNumericPrefixAndSuffix(currentNorm)

        if (remoteBase.isEmpty() || currentBase.isEmpty()) {
            return remoteNorm > currentNorm
        }

        val maxLen = maxOf(remoteBase.size, currentBase.size)
        for (i in 0 until maxLen) {
            val r = remoteBase.getOrElse(i) { 0 }
            val c = currentBase.getOrElse(i) { 0 }
            if (r != c) return r > c
        }

        // Same numeric prefix (e.g., "2.2" vs "2.2beta"): stable release > pre-release
        if (remoteSuffix.isEmpty() && currentSuffix.isNotEmpty()) return true
        if (remoteSuffix.isNotEmpty() && currentSuffix.isEmpty()) return false
        if (remoteSuffix.isEmpty() && currentSuffix.isEmpty()) return false

        return compareSuffixRank(remoteSuffix, currentSuffix) > 0
    }

    private fun extractNumericPrefixAndSuffix(normalized: String): Pair<List<Int>, String> {
        val match = NUMERIC_PREFIX_REGEX.matchEntire(normalized) ?: return emptyList<Int>() to normalized
        val nums = match.groupValues[1]
            .split('.')
            .mapNotNull { it.toIntOrNull() }
        val suffix = match.groupValues[2].trim()
        return nums to suffix
    }

    private fun compareSuffixRank(remoteSuffix: String, currentSuffix: String): Int {
        fun stageWeight(s: String): Int = when {
            s.startsWith("rc") -> 3
            s.startsWith("beta") || s.startsWith("b") -> 2
            s.startsWith("alpha") || s.startsWith("a") -> 1
            else -> 0
        }
        val rStage = stageWeight(remoteSuffix)
        val cStage = stageWeight(currentSuffix)
        if (rStage != cStage) return rStage.compareTo(cStage)

        val rNum = remoteSuffix.dropWhile { !it.isDigit() }.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        val cNum = currentSuffix.dropWhile { !it.isDigit() }.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        if (rNum != cNum) return rNum.compareTo(cNum)

        return remoteSuffix.compareTo(currentSuffix)
    }
}
