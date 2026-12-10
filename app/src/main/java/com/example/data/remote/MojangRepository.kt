package com.example.data.remote

import android.content.Context
import com.example.data.model.AssetIndexFile
import com.example.data.model.DownloadArtifact
import com.example.data.model.LibraryEntry
import com.example.data.model.VersionCategory
import com.example.data.model.VersionDetail
import com.example.data.model.VersionEntry
import com.example.data.model.VersionManifestResponse
import com.squareup.moshi.Moshi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

class MojangRepository(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val moshi: Moshi
) {
    private val manifestAdapter = moshi.adapter(VersionManifestResponse::class.java)
    private val detailAdapter = moshi.adapter(VersionDetail::class.java)
    private val assetIndexAdapter = moshi.adapter(AssetIndexFile::class.java)

    private val manifestCacheFile: File
        get() = File(context.filesDir, "version_manifest_v2.json")

    fun instanceDir(versionId: String): File =
        File(context.filesDir, "instances/$versionId").apply { mkdirs() }

    fun librariesDir(): File =
        File(context.filesDir, "libraries").apply { mkdirs() }

    fun assetsObjectsDir(): File =
        File(context.filesDir, "assets/objects").apply { mkdirs() }

    fun assetsIndexesDir(): File =
        File(context.filesDir, "assets/indexes").apply { mkdirs() }

    fun isVersionInstalled(versionId: String): Boolean {
        val dir = File(context.filesDir, "instances/$versionId")
        val jar = File(dir, "$versionId.jar")
        val json = File(dir, "$versionId.json")
        return jar.exists() && jar.length() > 0L && json.exists()
    }

    suspend fun fetchVersionManifest(forceRefresh: Boolean = false): VersionManifestResponse =
        withContext(Dispatchers.IO) {
            if (!forceRefresh && manifestCacheFile.exists()) {
                val ageMs = System.currentTimeMillis() - manifestCacheFile.lastModified()
                if (ageMs < MANIFEST_CACHE_TTL_MS) {
                    readCachedManifest()?.let { return@withContext it }
                }
            }

            val request = Request.Builder()
                .url(VERSION_MANIFEST_URL)
                .header("Accept", "application/json")
                .build()

            try {
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("Mojang manifest HTTP ${response.code}")
                    }
                    val body = response.body?.string()
                        ?: throw IOException("Empty Mojang manifest body")
                    val parsed = manifestAdapter.fromJson(body)
                        ?: throw IOException("Failed to parse version_manifest_v2.json")
                    manifestCacheFile.writeText(body)
                    parsed
                }
            } catch (e: Exception) {
                readCachedManifest() ?: throw e
            }
        }

    private fun readCachedManifest(): VersionManifestResponse? {
        if (!manifestCacheFile.exists()) return null
        return runCatching {
            manifestAdapter.fromJson(manifestCacheFile.readText())
        }.getOrNull()
    }

    fun filterVersions(
        versions: List<VersionEntry>,
        category: VersionCategory,
        query: String
    ): List<VersionEntry> {
        val trimmed = query.trim().lowercase()
        return versions.filter { entry ->
            val categoryMatch = category == VersionCategory.ALL || entry.category == category
            val queryMatch = trimmed.isEmpty() || entry.id.lowercase().contains(trimmed)
            categoryMatch && queryMatch
        }
    }

    suspend fun fetchVersionDetail(entry: VersionEntry): VersionDetail =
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
                    throw IOException("Version detail HTTP ${response.code} for ${entry.id}")
                }
                val body = response.body?.string()
                    ?: throw IOException("Empty version JSON for ${entry.id}")
                val parsed = detailAdapter.fromJson(body)
                    ?: throw IOException("Invalid version JSON for ${entry.id}")
                localJson.writeText(body)
                parsed
            }
        }

    fun parseAssetIndex(file: File): AssetIndexFile? {
        if (!file.exists()) return null
        return runCatching { assetIndexAdapter.fromJson(file.readText()) }.getOrNull()
    }

    /**
     * Evaluates Mojang OS rules for Linux/Android runtime compatibility.
     */
    fun resolveRequiredLibraries(detail: VersionDetail): List<DownloadArtifact> {
        val archBits = if (com.example.engine.JavaRuntimeManager(context).is32BitDevice()) "32" else "64"
        val artifacts = mutableListOf<DownloadArtifact>()
        for (lib in detail.libraries) {
            if (!isLibraryAllowedForAndroid(lib)) continue
            lib.downloads?.artifact?.let { artifacts.add(it) }
            // Check Linux native classifier if declared (remapped to ARM/x86 LWJGL builds at runtime)
            val linuxClassifier = lib.natives?.get("linux")
                ?.replace("\${arch}", archBits)
            if (linuxClassifier != null) {
                lib.downloads?.classifiers?.get(linuxClassifier)?.let { artifacts.add(it) }
            }
        }
        return artifacts
    }

    private fun isLibraryAllowedForAndroid(lib: LibraryEntry): Boolean {
        val rules = lib.rules ?: return true
        var allowed = false
        for (rule in rules) {
            val osName = rule.os?.name
            val matches = osName == null || osName == "linux"
            if (matches) {
                allowed = rule.action == "allow"
            }
        }
        return allowed
    }

    companion object {
        const val VERSION_MANIFEST_URL =
            "https://launchermeta.mojang.com/mc/game/version_manifest_v2.json"
        private const val MANIFEST_CACHE_TTL_MS = 1000L * 60L * 15L // 15 minutes
    }
}
