package com.example.data.remote

import android.content.Context
import com.example.data.model.AssetIndexFile
import com.example.data.model.DownloadArtifact
import com.example.data.model.LibraryEntry
import com.example.data.model.VersionArgItemAdapter
import com.example.data.model.VersionCategory
import com.example.data.model.VersionDetail
import com.example.data.model.VersionEntry
import com.example.data.model.VersionManifestResponse
import com.example.engine.VersionInstaller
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
    baseMoshi: Moshi
) {
    private val moshi: Moshi = baseMoshi.newBuilder()
        .add(VersionArgItemAdapter())
        .build()

    private val manifestAdapter = moshi.adapter(VersionManifestResponse::class.java)
    private val detailAdapter = moshi.adapter(VersionDetail::class.java)
    private val assetIndexAdapter = moshi.adapter(AssetIndexFile::class.java)

    fun minecraftDir(): File = VersionInstaller.resolveMinecraftDir(context)

    private val manifestCacheFile: File
        get() = File(minecraftDir(), "version_manifest_v2.json")

    fun versionDir(versionId: String): File =
        File(minecraftDir(), "versions/$versionId").apply { mkdirs() }

    fun librariesDir(): File =
        File(minecraftDir(), "libraries").apply { mkdirs() }

    fun assetsObjectsDir(): File =
        File(minecraftDir(), "assets/objects").apply { mkdirs() }

    fun assetsIndexesDir(): File =
        File(minecraftDir(), "assets/indexes").apply { mkdirs() }

    fun isVersionInstalled(versionId: String): Boolean =
        VersionInstaller.isVersionInstalled(minecraftDir(), versionId)

    fun scanInstalledModloaderProfiles(): List<VersionEntry> =
        Companion.scanInstalledModloaderProfiles(minecraftDir(), detailAdapter)

    suspend fun fetchVersionManifest(forceRefresh: Boolean = false): VersionManifestResponse =
        withContext(Dispatchers.IO) {
            val baseManifest = run {
                if (!forceRefresh && manifestCacheFile.exists()) {
                    val ageMs = System.currentTimeMillis() - manifestCacheFile.lastModified()
                    if (ageMs < MANIFEST_CACHE_TTL_MS) {
                        readCachedManifest()?.let { return@run it }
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
                        manifestCacheFile.parentFile?.mkdirs()
                        manifestCacheFile.writeText(body)
                        parsed
                    }
                } catch (e: Exception) {
                    readCachedManifest() ?: throw e
                }
            }

            val customProfiles = scanInstalledModloaderProfiles()
            if (customProfiles.isEmpty()) {
                baseManifest
            } else {
                val customIds = customProfiles.map { it.id }.toSet()
                val combined = customProfiles + baseManifest.versions.filterNot { it.id in customIds }
                baseManifest.copy(versions = combined)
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
            val localJson = File(versionDir(entry.id), "${entry.id}.json")
            if (localJson.exists() && localJson.length() > 0L) {
                runCatching { detailAdapter.fromJson(localJson.readText()) }
                    .getOrNull()
                    ?.let { raw ->
                        return@withContext VersionInstaller.resolveMergedVersionDetail(minecraftDir(), raw)
                    }
            }

            if (entry.url.startsWith("file:", ignoreCase = true)) {
                val file = runCatching { File(java.net.URI(entry.url)) }.getOrNull()
                if (file != null && file.exists()) {
                    val raw = detailAdapter.fromJson(file.readText())
                        ?: throw IOException("Invalid local version JSON for ${entry.id}")
                    return@withContext VersionInstaller.resolveMergedVersionDetail(minecraftDir(), raw)
                }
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
                localJson.parentFile?.mkdirs()
                localJson.writeText(body)
                VersionInstaller.resolveMergedVersionDetail(minecraftDir(), parsed)
            }
        }

    fun parseAssetIndex(file: File): AssetIndexFile? {
        if (!file.exists()) return null
        return runCatching { assetIndexAdapter.fromJson(file.readText()) }.getOrNull()
    }

    fun resolveRequiredLibraries(detail: VersionDetail): List<DownloadArtifact> {
        val artifacts = mutableListOf<DownloadArtifact>()
        for (lib in detail.libraries) {
            if (!VersionInstaller.isLibraryAllowedOnAndroid(lib)) continue
            VersionInstaller.resolveLibraryArtifact(lib)?.let { artifacts.add(it) }
        }
        return artifacts
    }

    companion object {
        const val VERSION_MANIFEST_URL =
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
        private const val MANIFEST_CACHE_TTL_MS = 1000L * 60L * 15L // 15 minutes

        private val sharedDetailAdapter by lazy {
            Moshi.Builder()
                .add(VersionArgItemAdapter())
                .build()
                .adapter(VersionDetail::class.java)
        }

        fun scanInstalledModloaderProfiles(
            mcDir: File,
            adapter: com.squareup.moshi.JsonAdapter<VersionDetail> = sharedDetailAdapter
        ): List<VersionEntry> {
            val versionsDir = File(mcDir, "versions")
            if (!versionsDir.exists() || !versionsDir.isDirectory) return emptyList()
            val found = mutableListOf<VersionEntry>()
            versionsDir.listFiles()?.forEach { dir ->
                if (!dir.isDirectory) return@forEach
                val jsonFile = File(dir, "${dir.name}.json")
                if (!jsonFile.exists() || jsonFile.length() == 0L) return@forEach
                val detail = runCatching { adapter.fromJson(jsonFile.readText()) }.getOrNull()
                    ?: return@forEach
                val isFabric = detail.id.contains("fabric-loader", ignoreCase = true) ||
                    detail.mainClass.contains("fabricmc", ignoreCase = true)
                val isForge = detail.id.contains("forge", ignoreCase = true) ||
                    detail.mainClass.contains("minecraftforge", ignoreCase = true) ||
                    detail.mainClass.contains("cpw.mods", ignoreCase = true)
                if (isFabric || isForge || !detail.inheritsFrom.isNullOrBlank()) {
                    val modloader = when {
                        isFabric -> "FABRIC"
                        isForge -> "FORGE"
                        else -> null
                    }
                    val timeStr = detail.releaseTime ?: "2026-01-01T00:00:00+00:00"
                    found.add(
                        VersionEntry(
                            id = detail.id,
                            type = detail.type.ifBlank { "release" },
                            url = jsonFile.toURI().toString(),
                            time = timeStr,
                            releaseTime = timeStr,
                            modloader = modloader
                        )
                    )
                }
            }
            return found.sortedByDescending { it.releaseTime }
        }
    }
}
