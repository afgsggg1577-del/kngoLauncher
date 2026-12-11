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
import okhttp3.Request
import java.io.IOException

@JsonClass(generateAdapter = true)
data class GitHubReleaseDto(
    @Json(name = "tag_name") val tagName: String = "",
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

/**
 * Queries the official `PojavLauncherTeam` GitHub Releases API to resolve:
 *  1. Multi-arch `.tar.xz` JRE packages (Java 8, 17, 21) from `android-openjdk-build-multiarch`
 *     covering ALL Android ABIs:
 *       - `arm64-v8a` -> `arm64` / `aarch64`
 *       - `armeabi-v7a` -> `arm32` / `arm`
 *       - `x86_64` -> `x86_64`
 *       - `x86` -> `x86`
 *  2. Pre-built native graphics & LWJGL libraries (`libgl4es_114.so`, `liblwjgl.so`,
 *     `liblwjgl_opengl.so`, `libopenal.so`, `libpojavexec.so`) from `PojavLauncher`
 *
 * Includes resilient fallback release URLs for GitHub API rate limits and a clean
 * Java 8 fallback notice when 64-bit-only runtimes (e.g. Java 21) are requested on 32-bit CPUs.
 */
class PojavRuntimeFetcher(
    private val httpClient: OkHttpClient,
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

    suspend fun resolveJreArchive(
        runtime: JvmRuntime,
        primaryAbi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()
    ): RuntimeArchiveDescriptor = withContext(Dispatchers.IO) {
        val archToken = mapAbiToOpenJdkArch(primaryAbi)
        val androidAbi = mapAbiToAndroidFolder(primaryAbi)

        val apiReleases = runCatching {
            val req = Request.Builder()
                .url(OPENJDK_RELEASES_API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", USER_AGENT)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("GitHub API HTTP ${resp.code}")
                }
                val body = resp.body?.string().orEmpty()
                releaseListAdapter.fromJson(body)
            }
        }.getOrNull()

        if (apiReleases != null) {
            resolveFromReleasesWith32BitFallback(apiReleases, runtime, primaryAbi)
        } else {
            if (is32BitAbi(primaryAbi) && runtime != JvmRuntime.JAVA_8) {
                build32BitFallbackDescriptor(runtime, archToken, androidAbi)
            } else {
                buildFallbackRuntimeDescriptor(runtime, archToken, androidAbi)
            }
        }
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

        // If 64-bit-only runtime (e.g. Java 21, or Java 17 without 32-bit build) is unavailable on 32-bit ABI,
        // cleanly fall back to Java 8 and attach a user-facing compatibility notice.
        if (is32BitAbi(primaryAbi) && runtime != JvmRuntime.JAVA_8) {
            val jre8Exact = parseBestRuntimeAsset(releases, JvmRuntime.JAVA_8, archToken, androidAbi)
                ?: buildFallbackRuntimeDescriptor(JvmRuntime.JAVA_8, archToken, androidAbi)
            return jre8Exact.copy(
                isUnsupportedOn32Bit = true,
                fallbackRuntime = JvmRuntime.JAVA_8,
                compatibilityNotice = build32BitCompatibilityNotice(runtime, androidAbi)
            )
        }

        return buildFallbackRuntimeDescriptor(runtime, archToken, androidAbi)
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
        val prefix = "jre${runtime.majorVersion}-"
        for (release in releases) {
            for (asset in release.assets) {
                val name = asset.name
                val url = asset.browserDownloadUrl
                if (name.startsWith(prefix, ignoreCase = true) &&
                    name.endsWith(".tar.xz", ignoreCase = true) &&
                    matchesArchToken(name, archToken) &&
                    url.isNotBlank()
                ) {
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

        val apiResult = runCatching {
            val req = Request.Builder()
                .url(POJAV_LATEST_RELEASE_API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", USER_AGENT)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("GitHub API HTTP ${resp.code}")
                }
                val body = resp.body?.string().orEmpty()
                parsePojavReleaseAssetFromJson(body, androidAbi)
            }
        }.getOrNull()

        apiResult ?: PojavNativesDescriptor(
            abi = androidAbi,
            assetName = "PojavLauncher-gl4es-$androidAbi.apk",
            downloadUrl = FALLBACK_POJAV_RELEASE_APK_URL,
            expectedSize = 0L,
            isFallback = true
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
        // Prefer ABI-specific APK/zip first, then universal APK containing lib/<abi>/*.so
        var universalMatch: PojavNativesDescriptor? = null
        for (asset in release.assets) {
            val name = asset.name
            val url = asset.browserDownloadUrl
            if (url.isBlank()) continue
            val lower = name.lowercase()
            if (lower.endsWith(".apk") || lower.endsWith(".zip")) {
                val desc = PojavNativesDescriptor(
                    abi = androidAbi,
                    assetName = name,
                    downloadUrl = url,
                    expectedSize = asset.size,
                    isFallback = false
                )
                if (lower.contains(androidAbi.lowercase())) {
                    return desc
                }
                if (universalMatch == null) {
                    universalMatch = desc
                }
            }
        }
        return universalMatch
    }

    private fun matchesArchToken(assetName: String, archToken: String): Boolean {
        val lower = assetName.lowercase()
        return when (archToken) {
            "arm64" -> lower.contains("arm64") || lower.contains("aarch64")
            "arm32", "arm" -> (lower.contains("arm32") || lower.contains("-arm-") || lower.contains("-arm.") || lower.contains("_arm")) &&
                !lower.contains("arm64") && !lower.contains("aarch64")
            "x86_64" -> lower.contains("x86_64") || lower.contains("amd64") || lower.contains("x64")
            "x86" -> (lower.contains("-x86-") || lower.contains("-x86.") || lower.contains("_x86") || lower.contains("i386") || lower.contains("i686")) &&
                !lower.contains("x86_64")
            else -> lower.contains(archToken)
        }
    }

    private fun build32BitFallbackDescriptor(
        requestedRuntime: JvmRuntime,
        archToken: String,
        androidAbi: String
    ): RuntimeArchiveDescriptor {
        val base = buildFallbackRuntimeDescriptor(JvmRuntime.JAVA_8, archToken, androidAbi)
        return base.copy(
            isUnsupportedOn32Bit = true,
            fallbackRuntime = JvmRuntime.JAVA_8,
            compatibilityNotice = build32BitCompatibilityNotice(requestedRuntime, androidAbi)
        )
    }

    private fun buildFallbackRuntimeDescriptor(
        runtime: JvmRuntime,
        archToken: String,
        androidAbi: String
    ): RuntimeArchiveDescriptor {
        val tag = when (runtime) {
            JvmRuntime.JAVA_8 -> "jre8-pojav"
            JvmRuntime.JAVA_17 -> "jre17-pojav"
            JvmRuntime.JAVA_21 -> "jre21-pojav"
        }
        val githubArch = if (archToken == "arm32") "arm" else archToken
        val fileName = "jre${runtime.majorVersion}-$githubArch-release.tar.xz"
        val fallbackUrl =
            "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases/download/$tag/$fileName"
        return RuntimeArchiveDescriptor(
            runtime = runtime,
            abi = androidAbi,
            fileName = fileName,
            downloadUrl = fallbackUrl,
            expectedSize = 0L,
            isFallback = true
        )
    }

    companion object {
        const val OPENJDK_RELEASES_API =
            "https://api.github.com/repos/PojavLauncherTeam/android-openjdk-build-multiarch/releases"
        const val POJAV_LATEST_RELEASE_API =
            "https://api.github.com/repos/PojavLauncherTeam/PojavLauncher/releases/latest"
        private const val FALLBACK_POJAV_RELEASE_APK_URL =
            "https://github.com/PojavLauncherTeam/PojavLauncher/releases/latest/download/PojavLauncher.apk"
        private const val USER_AGENT = "kngoLauncher-Android-Launcher"
    }
}
