package com.example.engine

import android.os.Build
import com.example.data.model.JvmRuntime
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

@JsonClass(generateAdapter = true)
data class GitHubReleaseDto(
    @Json(name = "tag_name") val tagName: String = "",
    val draft: Boolean = false,
    val assets: List<GitHubAssetDto> = emptyList()
)

@JsonClass(generateAdapter = true)
data class GitHubAssetDto(
    val name: String = "",
    @Json(name = "browser_download_url") val browserDownloadUrl: String = "",
    val size: Long = 0L
)

data class RuntimeArchiveDescriptor(
    val runtime: JvmRuntime,
    val abi: String,
    val fileName: String,
    val downloadUrl: String,
    val expectedSize: Long = 0L,
    val isFallback: Boolean = false,
    val isUnsupportedOn32Bit: Boolean = false,
    val fallbackRuntime: JvmRuntime? = null,
    val compatibilityNotice: String? = null
)

data class PojavNativesDescriptor(
    val abi: String,
    val assetName: String,
    val downloadUrl: String,
    val expectedSize: Long = 0L,
    val isFallback: Boolean = false
)

class RuntimeDownloadException(
    val httpCode: Int?,
    val attemptedUrl: String,
    val detectedAbi: String,
    override val message: String,
    cause: Throwable? = null
) : IOException(message, cause)

/**
 * Dynamic GitHub Releases API resolver and manual-redirect downloader for Android-compiled
 * `.tar.xz` / `.zip` JRE runtimes (`PojavLauncherTeam/android-openjdk-build-multiarch` with
 * fallback to `FoldCraftLauncher/FCL-Runtime`) and PojavLauncher native `.so` bundles.
 *
 * Strictly uses Android-compiled Bionic runtimes (never desktop Linux Adoptium binaries)
 * and follows HTTP 301/302/303/307/308 cross-host redirects manually with
 * `User-Agent: kngoLauncher-Android`.
 */
class PojavRuntimeFetcher(
    @Suppress("unused") private val httpClient: OkHttpClient = OkHttpClient(),
    private val moshi: Moshi = Moshi.Builder().build()
) {
    private val releaseListAdapter = moshi.adapter<List<GitHubReleaseDto>>(
        Types.newParameterizedType(List::class.java, GitHubReleaseDto::class.java)
    )
    private val singleReleaseAdapter = moshi.adapter(GitHubReleaseDto::class.java)

    fun mapAbiToOpenJdkArch(abi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()): String {
        val lower = abi.lowercase()
        return when {
            lower.contains("arm64") || lower.contains("aarch64") -> "arm64"
            lower.contains("armeabi") || lower == "arm" || lower.contains("arm32") -> "arm32"
            lower.contains("x86_64") || lower.contains("amd64") -> "x86_64"
            lower.contains("x86") || lower.contains("i386") || lower.contains("i686") -> "x86"
            else -> "arm64"
        }
    }

    fun mapAbiToJreLibSubArch(abi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()): String {
        val lower = abi.lowercase()
        return when {
            lower.contains("arm64") || lower.contains("aarch64") -> "aarch64"
            lower.contains("armeabi") || lower == "arm" || lower.contains("arm32") -> "arm"
            lower.contains("x86_64") || lower.contains("amd64") -> "amd64"
            lower.contains("x86") || lower.contains("i386") || lower.contains("i686") -> "i386"
            else -> "aarch64"
        }
    }

    fun mapAbiToAndroidFolder(abi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()): String {
        val lower = abi.lowercase()
        return when {
            lower.contains("arm64") || lower.contains("aarch64") -> "arm64-v8a"
            lower.contains("armeabi") || lower == "arm" || lower.contains("arm32") -> "armeabi-v7a"
            lower.contains("x86_64") || lower.contains("amd64") -> "x86_64"
            lower.contains("x86") || lower.contains("i386") || lower.contains("i686") -> "x86"
            else -> "arm64-v8a"
        }
    }

    fun is32BitAbi(abi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()): Boolean {
        val androidAbi = mapAbiToAndroidFolder(abi)
        return androidAbi == "armeabi-v7a" || androidAbi == "x86"
    }

    fun build32BitCompatibilityNotice(runtime: JvmRuntime, androidAbi: String): String =
        "32-bit device ($androidAbi) detected: ${runtime.displayName} is only available for 64-bit architectures (arm64-v8a / x86_64). Please select Minecraft 1.16.5 or older using Java 8."

    /**
     * Queries `PojavLauncherTeam/android-openjdk-build-multiarch` first, then falls back to
     * `FoldCraftLauncher/FCL-Runtime` (`releases` endpoint) to locate a valid Android-compiled
     * `.tar.xz` / `.zip` runtime matching [runtime] and [primaryAbi].
     */
    suspend fun resolveJreArchive(
        runtime: JvmRuntime,
        primaryAbi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()
    ): RuntimeArchiveDescriptor = withContext(Dispatchers.IO) {
        val androidAbi = mapAbiToAndroidFolder(primaryAbi)
        val archToken = mapAbiToOpenJdkArch(primaryAbi)
        val failures = mutableListOf<String>()

        // 1. Primary source: PojavLauncherTeam/android-openjdk-build-multiarch
        val primaryReleases = try {
            fetchReleasesFromApi(OPENJDK_RELEASES_API, androidAbi)
        } catch (err: RuntimeDownloadException) {
            failures.add("Primary API (${err.httpCode ?: "I/O"}) ${err.attemptedUrl}: ${err.message}")
            null
        }

        if (primaryReleases != null) {
            findMatchingAssetOrNull(primaryReleases, runtime, archToken, androidAbi, primaryAbi, isFallbackRepo = false)
                ?.let { return@withContext it }
            failures.add("Primary API returned ${primaryReleases.size} releases but no JRE ${runtime.majorVersion} asset for ABI $androidAbi")
        }

        // 2. Fallback source: FoldCraftLauncher/FCL-Runtime
        val fclReleases = try {
            fetchReleasesFromApi(FCL_RUNTIME_RELEASES_API, androidAbi)
        } catch (err: RuntimeDownloadException) {
            failures.add("Fallback API (${err.httpCode ?: "I/O"}) ${err.attemptedUrl}: ${err.message}")
            null
        }

        if (fclReleases != null) {
            findMatchingAssetOrNull(fclReleases, runtime, archToken, androidAbi, primaryAbi, isFallbackRepo = true)
                ?.let { return@withContext it }
            failures.add("FCL fallback API returned ${fclReleases.size} releases but no JRE ${runtime.majorVersion} asset for ABI $androidAbi")
        }

        // 3. 32-bit compatibility fallback if requested runtime >= 17 on 32-bit CPU
        if (is32BitAbi(primaryAbi) && runtime != JvmRuntime.JAVA_8) {
            val combinedReleases = (primaryReleases.orEmpty() + fclReleases.orEmpty())
            val jre8Asset = parseBestRuntimeAsset(combinedReleases, JvmRuntime.JAVA_8, archToken, androidAbi)
            if (jre8Asset != null) {
                return@withContext jre8Asset.copy(
                    isUnsupportedOn32Bit = true,
                    fallbackRuntime = JvmRuntime.JAVA_8,
                    compatibilityNotice = build32BitCompatibilityNotice(runtime, androidAbi)
                )
            }
        }

        val lastUrl = if (fclReleases == null) FCL_RUNTIME_RELEASES_API else OPENJDK_RELEASES_API
        throw RuntimeDownloadException(
            httpCode = null,
            attemptedUrl = lastUrl,
            detectedAbi = androidAbi,
            message = "Unable to resolve Android JRE ${runtime.majorVersion} for ABI $androidAbi.\n" +
                failures.joinToString("\n")
        )
    }

    private fun findMatchingAssetOrNull(
        releases: List<GitHubReleaseDto>,
        runtime: JvmRuntime,
        archToken: String,
        androidAbi: String,
        primaryAbi: String,
        isFallbackRepo: Boolean
    ): RuntimeArchiveDescriptor? {
        val exact = parseBestRuntimeAsset(releases, runtime, archToken, androidAbi)
        if (exact != null) {
            return exact.copy(isFallback = isFallbackRepo)
        }
        if (is32BitAbi(primaryAbi) && runtime != JvmRuntime.JAVA_8) {
            val jre8Exact = parseBestRuntimeAsset(releases, JvmRuntime.JAVA_8, archToken, androidAbi)
            if (jre8Exact != null) {
                return jre8Exact.copy(
                    isFallback = isFallbackRepo,
                    isUnsupportedOn32Bit = true,
                    fallbackRuntime = JvmRuntime.JAVA_8,
                    compatibilityNotice = build32BitCompatibilityNotice(runtime, androidAbi)
                )
            }
        }
        return null
    }

    fun resolveFromReleasesWith32BitFallback(
        releases: List<GitHubReleaseDto>,
        runtime: JvmRuntime,
        primaryAbi: String
    ): RuntimeArchiveDescriptor {
        val archToken = mapAbiToOpenJdkArch(primaryAbi)
        val androidAbi = mapAbiToAndroidFolder(primaryAbi)

        val exact = parseBestRuntimeAsset(releases, runtime, archToken, androidAbi)
        if (exact != null) return exact

        if (is32BitAbi(primaryAbi) && runtime != JvmRuntime.JAVA_8) {
            val jre8Exact = parseBestRuntimeAsset(releases, JvmRuntime.JAVA_8, archToken, androidAbi)
            if (jre8Exact != null) {
                return jre8Exact.copy(
                    isUnsupportedOn32Bit = true,
                    fallbackRuntime = JvmRuntime.JAVA_8,
                    compatibilityNotice = build32BitCompatibilityNotice(runtime, androidAbi)
                )
            }
        }

        throw RuntimeDownloadException(
            httpCode = null,
            attemptedUrl = OPENJDK_RELEASES_API,
            detectedAbi = androidAbi,
            message = "No Android JRE ${runtime.majorVersion} archive matched ABI $androidAbi in release feed."
        )
    }

    fun parseBestRuntimeAssetFromJson(
        releasesJson: String,
        runtime: JvmRuntime,
        archToken: String,
        androidAbi: String
    ): RuntimeArchiveDescriptor? {
        val releases = releaseListAdapter.fromJson(releasesJson) ?: return null
        return parseBestRuntimeAsset(releases, runtime, archToken, androidAbi)
    }

    fun resolveFromJsonWith32BitFallback(
        releasesJson: String,
        runtime: JvmRuntime,
        primaryAbi: String
    ): RuntimeArchiveDescriptor {
        val releases = releaseListAdapter.fromJson(releasesJson).orEmpty()
        return resolveFromReleasesWith32BitFallback(releases, runtime, primaryAbi)
    }

    fun parseBestRuntimeAsset(
        releases: List<GitHubReleaseDto>,
        runtime: JvmRuntime,
        archToken: String,
        androidAbi: String
    ): RuntimeArchiveDescriptor? {
        val major = runtime.majorVersion
        for (release in releases) {
            if (release.draft) continue
            for (asset in release.assets) {
                val name = asset.name
                val url = asset.browserDownloadUrl
                if (url.isBlank()) continue
                val lower = name.lowercase()
                val isSupportedArchive = lower.endsWith(".tar.xz") || lower.endsWith(".zip")
                if (!isSupportedArchive || isDesktopNonAndroidBinary(lower)) continue

                val matchesVersion = matchesRuntimeMajor(lower, release.tagName.lowercase(), major)
                if (matchesVersion && matchesArchToken(lower, archToken, androidAbi)) {
                    return RuntimeArchiveDescriptor(
                        runtime = runtime,
                        abi = androidAbi,
                        fileName = name,
                        downloadUrl = url,
                        expectedSize = asset.size,
                        isFallback = false
                    )
                }
            }
        }
        return null
    }

    suspend fun resolvePojavNativesBundle(
        primaryAbi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()
    ): PojavNativesDescriptor = withContext(Dispatchers.IO) {
        val androidAbi = mapAbiToAndroidFolder(primaryAbi)
        val errors = mutableListOf<String>()

        // 1. Try PojavLauncherTeam/PojavLauncher latest release
        try {
            val body = fetchTextWithManualRedirects(
                initialUrl = POJAV_LATEST_RELEASE_API,
                detectedAbi = androidAbi,
                acceptHeader = "application/vnd.github+json"
            )
            parsePojavReleaseAssetFromJson(body, androidAbi)?.let { return@withContext it }
            errors.add("PojavLauncher latest release contained no APK/ZIP for $androidAbi")
        } catch (err: RuntimeDownloadException) {
            errors.add("HTTP ${err.httpCode ?: "I/O"} at ${err.attemptedUrl}: ${err.message}")
        }

        // 2. Try PojavLauncherTeam/PojavLauncher releases array (in case latest is pre-release/missing)
        try {
            val releases = fetchReleasesFromApi(POJAV_ALL_RELEASES_API, androidAbi)
            for (release in releases) {
                if (release.draft) continue
                parsePojavReleaseAsset(release, androidAbi)?.let { return@withContext it }
            }
            errors.add("PojavLauncher releases feed contained no APK/ZIP for $androidAbi")
        } catch (err: RuntimeDownloadException) {
            errors.add("HTTP ${err.httpCode ?: "I/O"} at ${err.attemptedUrl}: ${err.message}")
        }

        // 3. Fallback to FoldCraftLauncher/FCL-Runtime releases for native .so / bundle ZIP
        try {
            val fclReleases = fetchReleasesFromApi(FCL_RUNTIME_RELEASES_API, androidAbi)
            for (release in fclReleases) {
                if (release.draft) continue
                parsePojavReleaseAsset(release, androidAbi)?.let {
                    return@withContext it.copy(isFallback = true)
                }
            }
        } catch (err: RuntimeDownloadException) {
            errors.add("FCL fallback HTTP ${err.httpCode ?: "I/O"} at ${err.attemptedUrl}: ${err.message}")
        }

        throw RuntimeDownloadException(
            httpCode = null,
            attemptedUrl = POJAV_LATEST_RELEASE_API,
            detectedAbi = androidAbi,
            message = "Unable to resolve Android native graphics bundle for $androidAbi.\n" +
                errors.joinToString("\n")
        )
    }

    fun parsePojavReleaseAssetFromJson(
        releaseJson: String,
        androidAbi: String
    ): PojavNativesDescriptor? {
        val release = singleReleaseAdapter.fromJson(releaseJson) ?: return null
        return parsePojavReleaseAsset(release, androidAbi)
    }

    fun parsePojavReleaseAsset(release: GitHubReleaseDto, androidAbi: String): PojavNativesDescriptor? {
        var universalMatch: PojavNativesDescriptor? = null
        val abiLower = androidAbi.lowercase()
        val archToken = mapAbiToOpenJdkArch(androidAbi).lowercase()
        for (asset in release.assets) {
            val name = asset.name
            val url = asset.browserDownloadUrl
            if (url.isBlank()) continue
            val lower = name.lowercase()
            if (lower.endsWith(".apk") || lower.endsWith(".zip")) {
                if (isDesktopNonAndroidBinary(lower)) continue
                val desc = PojavNativesDescriptor(
                    abi = androidAbi,
                    assetName = name,
                    downloadUrl = url,
                    expectedSize = asset.size,
                    isFallback = false
                )
                if (lower.contains(abiLower) || matchesArchToken(lower, archToken, androidAbi)) {
                    return desc
                }
                if (lower.contains("universal") || lower.contains("pojav") || universalMatch == null) {
                    universalMatch = desc
                }
            }
        }
        return universalMatch
    }

    private fun fetchReleasesFromApi(apiUrl: String, detectedAbi: String): List<GitHubReleaseDto> {
        val body = fetchTextWithManualRedirects(
            initialUrl = apiUrl,
            detectedAbi = detectedAbi,
            acceptHeader = "application/vnd.github+json"
        )
        return releaseListAdapter.fromJson(body) ?: throw RuntimeDownloadException(
            httpCode = 200,
            attemptedUrl = apiUrl,
            detectedAbi = detectedAbi,
            message = "Failed to parse GitHub Releases JSON from $apiUrl"
        )
    }

    fun fetchTextWithManualRedirects(
        initialUrl: String,
        detectedAbi: String,
        acceptHeader: String? = null
    ): String {
        val (connection, finalUrl) = openConnectionWithManualRedirects(
            initialUrl = initialUrl,
            detectedAbi = detectedAbi,
            acceptHeader = acceptHeader
        )
        return try {
            BufferedReader(InputStreamReader(connection.inputStream)).use { it.readText() }
        } catch (io: IOException) {
            if (io is RuntimeDownloadException) throw io
            throw RuntimeDownloadException(
                httpCode = runCatching { connection.responseCode }.getOrNull(),
                attemptedUrl = finalUrl,
                detectedAbi = detectedAbi,
                message = "Failed reading response from $finalUrl (ABI=$detectedAbi): ${io.message}",
                cause = io
            )
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Downloads a binary archive using `HttpURLConnection` with manual 301/302/303/307/308
     * cross-host redirect handling (`github.com` -> `objects.githubusercontent.com`) and
     * `User-Agent: kngoLauncher-Android`, streaming in 16KB chunks to keep RAM flat.
     */
    fun downloadFileWithManualRedirects(
        initialUrl: String,
        destination: File,
        detectedAbi: String,
        onBytesProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): File {
        if (initialUrl.isBlank()) {
            throw RuntimeDownloadException(
                httpCode = null,
                attemptedUrl = initialUrl,
                detectedAbi = detectedAbi,
                message = "Empty runtime download URL for ABI $detectedAbi"
            )
        }

        destination.absoluteFile.parentFile?.mkdirs()
        val partFile = File(destination.absoluteFile.parentFile, "${destination.name}.part")
        if (partFile.exists()) partFile.delete()

        val (connection, finalUrl) = openConnectionWithManualRedirects(
            initialUrl = initialUrl,
            detectedAbi = detectedAbi
        )
        try {
            val contentLength = connection.contentLength.toLong().coerceAtLeast(0L)
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var downloaded = 0L

            connection.inputStream.use { input ->
                FileOutputStream(partFile, false).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        onBytesProgress?.invoke(downloaded, contentLength)
                    }
                }
            }

            if (downloaded == 0L) {
                partFile.delete()
                throw RuntimeDownloadException(
                    httpCode = 200,
                    attemptedUrl = finalUrl,
                    detectedAbi = detectedAbi,
                    message = "Downloaded 0 bytes from $finalUrl (ABI=$detectedAbi)"
                )
            }

            if (destination.exists()) {
                destination.delete()
            }
            if (!partFile.renameTo(destination)) {
                partFile.copyTo(destination, overwrite = true)
                partFile.delete()
            }
            return destination
        } catch (io: IOException) {
            partFile.delete()
            if (io is RuntimeDownloadException) throw io
            throw RuntimeDownloadException(
                httpCode = runCatching { connection.responseCode }.getOrNull(),
                attemptedUrl = finalUrl,
                detectedAbi = detectedAbi,
                message = "Download stream failed at $finalUrl (ABI=$detectedAbi): ${io.message}",
                cause = io
            )
        } finally {
            connection.disconnect()
        }
    }

    fun openConnectionWithManualRedirects(
        initialUrl: String,
        detectedAbi: String,
        acceptHeader: String? = null,
        maxRedirects: Int = MAX_REDIRECTS
    ): Pair<HttpURLConnection, String> {
        var currentUrl = initialUrl
        for (hop in 0..maxRedirects) {
            val conn = try {
                (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    useCaches = false
                    setRequestProperty("User-Agent", USER_AGENT)
                    if (!acceptHeader.isNullOrBlank()) {
                        setRequestProperty("Accept", acceptHeader)
                    }
                }
            } catch (e: IOException) {
                throw RuntimeDownloadException(
                    httpCode = null,
                    attemptedUrl = currentUrl,
                    detectedAbi = detectedAbi,
                    message = "Connection setup failed for $currentUrl (ABI=$detectedAbi): ${e.message}",
                    cause = e
                )
            }

            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                conn.disconnect()
                throw RuntimeDownloadException(
                    httpCode = null,
                    attemptedUrl = currentUrl,
                    detectedAbi = detectedAbi,
                    message = "Network error contacting $currentUrl (ABI=$detectedAbi): ${e.message}",
                    cause = e
                )
            }

            if (code in REDIRECT_CODES) {
                val location = conn.getHeaderField("Location")?.trim().orEmpty()
                conn.disconnect()
                if (location.isBlank()) {
                    throw RuntimeDownloadException(
                        httpCode = code,
                        attemptedUrl = currentUrl,
                        detectedAbi = detectedAbi,
                        message = "HTTP $code redirect missing Location header at $currentUrl (ABI=$detectedAbi)"
                    )
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                continue
            }

            if (code !in 200..299) {
                val errSnippet = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(200)
                }.getOrNull().orEmpty()
                conn.disconnect()
                val extra = if (errSnippet.isNotBlank()) " ($errSnippet)" else ""
                throw RuntimeDownloadException(
                    httpCode = code,
                    attemptedUrl = currentUrl,
                    detectedAbi = detectedAbi,
                    message = "HTTP $code downloading $currentUrl (ABI=$detectedAbi)$extra"
                )
            }

            return conn to currentUrl
        }

        throw RuntimeDownloadException(
            httpCode = 310,
            attemptedUrl = currentUrl,
            detectedAbi = detectedAbi,
            message = "Too many redirects (>$maxRedirects) reaching $currentUrl (ABI=$detectedAbi)"
        )
    }

    private fun matchesRuntimeMajor(lowerAssetName: String, lowerTag: String, major: Int): Boolean {
        return when (major) {
            8 -> lowerAssetName.startsWith("jre8-") ||
                lowerAssetName.contains("jre8") ||
                lowerAssetName.contains("jre-8") ||
                lowerAssetName.contains("java8") ||
                lowerAssetName.contains("java-8") ||
                (lowerTag.contains("jre8") && !lowerAssetName.contains("17") && !lowerAssetName.contains("21"))
            17 -> lowerAssetName.startsWith("jre17-") ||
                lowerAssetName.contains("jre17") ||
                lowerAssetName.contains("jre-17") ||
                lowerAssetName.contains("java17") ||
                lowerAssetName.contains("java-17") ||
                (lowerTag.contains("jre17") && !lowerAssetName.contains("21"))
            21 -> lowerAssetName.startsWith("jre21-") ||
                lowerAssetName.contains("jre21") ||
                lowerAssetName.contains("jre-21") ||
                lowerAssetName.contains("java21") ||
                lowerAssetName.contains("java-21") ||
                lowerTag.contains("jre21")
            else -> lowerAssetName.contains("jre$major") || lowerAssetName.contains("java$major")
        }
    }

    private fun isDesktopNonAndroidBinary(lowerName: String): Boolean {
        return lowerName.contains("windows") ||
            lowerName.contains("win32") ||
            lowerName.contains("win64") ||
            lowerName.contains("macos") ||
            lowerName.contains("darwin") ||
            lowerName.contains("osx") ||
            lowerName.contains("adoptium") ||
            lowerName.contains("temurin") ||
            lowerName.contains("linux-x64") ||
            lowerName.contains("linux-aarch64") ||
            lowerName.endsWith(".sha256") ||
            lowerName.endsWith(".sha1") ||
            lowerName.endsWith(".sig")
    }

    private fun matchesArchToken(
        assetName: String,
        archToken: String,
        androidAbi: String = ""
    ): Boolean {
        val lower = assetName.lowercase()
        val abiLower = androidAbi.lowercase()
        if (abiLower.isNotBlank() && lower.contains(abiLower)) {
            if (archToken == "arm32" && (lower.contains("arm64") || lower.contains("aarch64"))) {
                return false
            }
            if (archToken == "x86" && lower.contains("x86_64")) {
                return false
            }
            return true
        }
        return when (archToken) {
            "arm64" -> lower.contains("arm64") || lower.contains("aarch64")
            "arm32", "arm" -> (lower.contains("arm32") || lower.contains("armeabi") || lower.contains("-arm-") || lower.contains("-arm.") || lower.contains("_arm")) &&
                !lower.contains("arm64") && !lower.contains("aarch64")
            "x86_64" -> lower.contains("x86_64") || lower.contains("amd64") || lower.contains("x64")
            "x86" -> (lower.contains("-x86-") || lower.contains("-x86.") || lower.contains("_x86") || lower.contains("i386") || lower.contains("i686") || lower == "x86.zip" || lower == "x86.tar.xz") &&
                !lower.contains("x86_64")
            else -> lower.contains(archToken)
        }
    }

    companion object {
        const val OPENJDK_RELEASES_API =
            "https://api.github.com/repos/PojavLauncherTeam/android-openjdk-build-multiarch/releases"
        const val FCL_RUNTIME_RELEASES_API =
            "https://api.github.com/repos/FoldCraftLauncher/FCL-Runtime/releases"
        const val POJAV_LATEST_RELEASE_API =
            "https://api.github.com/repos/PojavLauncherTeam/PojavLauncher/releases/latest"
        const val POJAV_ALL_RELEASES_API =
            "https://api.github.com/repos/PojavLauncherTeam/PojavLauncher/releases"
        private const val USER_AGENT = "kngoLauncher-Android"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val MAX_REDIRECTS = 8
        private const val STREAM_BUFFER_BYTES = 16 * 1024
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
