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

@JsonClass(generateAdapter = true)
internal data class GitHubReleaseDto(
    @Json(name = "tag_name") val tagName: String? = null,
    @Json(name = "html_url") val htmlUrl: String? = null,
    val draft: Boolean = false
)

/**
 * Ultra-lightweight GitHub Releases update checker backed by `HttpURLConnection`
 * with a 5-second timeout so offline/slow connections fail silently.
 */
object UpdateChecker {

    const val RELEASES_API_URL = "https://api.github.com/repos/afgsggg1577-del/kngoLauncher/releases"
    const val RELEASES_FALLBACK_URL = "https://github.com/afgsggg1577-del/kngoLauncher/releases"
    const val DISCORD_INVITE_URL = "https://discord.gg/9y5AWAKRrt"
    private const val TIMEOUT_MS = 5_000
    private const val USER_AGENT = "kngoLauncher-Android"

    private val moshi: Moshi by lazy { Moshi.Builder().build() }
    private val releasesListType = Types.newParameterizedType(List::class.java, GitHubReleaseDto::class.java)
    private val releasesAdapter by lazy { moshi.adapter<List<GitHubReleaseDto>>(releasesListType) }

    suspend fun checkForUpdate(currentVersionName: String): AppUpdateInfo? =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(RELEASES_API_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    useCaches = false
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("Accept", "application/vnd.github+json")
                }

                val statusCode = connection.responseCode
                if (statusCode !in 200..299) {
                    return@withContext null
                }

                val jsonText = BufferedReader(InputStreamReader(connection.inputStream)).use { reader ->
                    reader.readText()
                }
                parseUpdateFromReleasesJson(jsonText, currentVersionName)
            } catch (_: Throwable) {
                null
            } finally {
                connection?.disconnect()
            }
        }

    fun parseUpdateFromReleasesJson(jsonText: String, currentVersionName: String): AppUpdateInfo? {
        return try {
            val releases = releasesAdapter.fromJson(jsonText) ?: return null
            val releaseObj = releases.firstOrNull { !it.draft } ?: return null

            val rawTag = releaseObj.tagName?.trim().orEmpty()
            if (rawTag.isBlank()) return null

            val normalizedRemote = normalizeVersion(rawTag)
            if (!isNewerVersion(normalizedRemote, currentVersionName)) {
                return null
            }

            val htmlUrl = releaseObj.htmlUrl?.trim().orEmpty()
                .ifBlank { RELEASES_FALLBACK_URL }

            AppUpdateInfo(
                tagName = rawTag,
                normalizedVersion = normalizedRemote,
                htmlUrl = htmlUrl
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun normalizeVersion(version: String): String =
        version.trim().removePrefix("v").removePrefix("V").trim()

    fun isNewerVersion(remoteVersion: String, currentVersion: String): Boolean {
        val remoteNorm = normalizeVersion(remoteVersion)
        val currentNorm = normalizeVersion(currentVersion)
        if (remoteNorm.isBlank() || currentNorm.isBlank()) return false
        if (remoteNorm.equals(currentNorm, ignoreCase = true)) return false

        val (remoteBase, remoteSuffix) = splitBaseAndSuffix(remoteNorm)
        val (currentBase, currentSuffix) = splitBaseAndSuffix(currentNorm)

        val maxLen = maxOf(remoteBase.size, currentBase.size)
        for (i in 0 until maxLen) {
            val r = remoteBase.getOrElse(i) { 0 }
            val c = currentBase.getOrElse(i) { 0 }
            if (r != c) return r > c
        }

        // Same numeric base (e.g., "2.1" vs "2.1-beta"): stable > pre-release
        if (remoteSuffix.isEmpty() && currentSuffix.isNotEmpty()) return true
        if (remoteSuffix.isNotEmpty() && currentSuffix.isEmpty()) return false
        if (remoteSuffix.isEmpty() && currentSuffix.isEmpty()) return false

        return compareSuffixTokens(remoteSuffix, currentSuffix) > 0
    }

    private fun splitBaseAndSuffix(version: String): Pair<List<Int>, String> {
        val dashIndex = version.indexOf('-')
        val basePart = if (dashIndex >= 0) version.substring(0, dashIndex) else version
        val suffixPart = if (dashIndex >= 0) version.substring(dashIndex + 1).lowercase() else ""
        val numbers = basePart.split('.')
            .map { token -> token.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
        return numbers to suffixPart
    }

    private fun compareSuffixTokens(left: String, right: String): Int {
        val leftParts = left.split('.', '-', '_')
        val rightParts = right.split('.', '-', '_')
        val maxLen = maxOf(leftParts.size, rightParts.size)
        for (i in 0 until maxLen) {
            val l = leftParts.getOrNull(i).orEmpty()
            val r = rightParts.getOrNull(i).orEmpty()
            if (l == r) continue
            val lNum = l.toIntOrNull()
            val rNum = r.toIntOrNull()
            val cmp = if (lNum != null && rNum != null) {
                lNum.compareTo(rNum)
            } else {
                l.compareTo(r)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }
}
