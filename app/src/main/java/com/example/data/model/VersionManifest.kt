package com.example.data.model

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

enum class VersionCategory(val apiType: String, val displayLabel: String) {
    ALL("all", "All"),
    RELEASE("release", "Releases"),
    SNAPSHOT("snapshot", "Snapshots"),
    OLD_BETA("old_beta", "Old Beta"),
    OLD_ALPHA("old_alpha", "Old Alpha");

    companion object {
        fun fromApiType(type: String): VersionCategory {
            return entries.firstOrNull { it.apiType == type } ?: SNAPSHOT
        }
    }
}

@JsonClass(generateAdapter = true)
data class VersionManifestResponse(
    val latest: LatestVersions,
    val versions: List<VersionEntry>
)

@JsonClass(generateAdapter = true)
data class LatestVersions(
    val release: String,
    val snapshot: String
)

@JsonClass(generateAdapter = true)
data class VersionEntry(
    val id: String,
    val type: String,
    val url: String,
    val time: String,
    val releaseTime: String,
    val sha1: String? = null,
    val complianceLevel: Int? = null
) {
    val category: VersionCategory
        get() = VersionCategory.fromApiType(type)

    val shortReleaseDate: String
        get() = releaseTime.substringBefore('T')
}

@JsonClass(generateAdapter = true)
data class VersionDetail(
    val id: String,
    val type: String = "release",
    val mainClass: String = "net.minecraft.client.main.Main",
    val assets: String? = null,
    val assetIndex: AssetIndexInfo? = null,
    val downloads: VersionDownloads? = null,
    val javaVersion: JavaVersionInfo? = null,
    val libraries: List<LibraryEntry> = emptyList(),
    val minecraftArguments: String? = null,
    val minimumLauncherVersion: Int? = null,
    val releaseTime: String? = null
)

@JsonClass(generateAdapter = true)
data class AssetIndexInfo(
    val id: String,
    val sha1: String,
    val size: Long,
    val totalSize: Long = 0L,
    val url: String
)

@JsonClass(generateAdapter = true)
data class VersionDownloads(
    val client: DownloadArtifact? = null,
    val server: DownloadArtifact? = null
)

@JsonClass(generateAdapter = true)
data class DownloadArtifact(
    val path: String? = null,
    val sha1: String,
    val size: Long,
    val url: String
)

@JsonClass(generateAdapter = true)
data class JavaVersionInfo(
    val component: String? = null,
    val majorVersion: Int
)

@JsonClass(generateAdapter = true)
data class LibraryEntry(
    val name: String,
    val downloads: LibraryDownloads? = null,
    val rules: List<LibraryRule>? = null,
    val natives: Map<String, String>? = null
)

@JsonClass(generateAdapter = true)
data class LibraryDownloads(
    val artifact: DownloadArtifact? = null,
    val classifiers: Map<String, DownloadArtifact>? = null
)

@JsonClass(generateAdapter = true)
data class LibraryRule(
    val action: String,
    val os: OsRule? = null
)

@JsonClass(generateAdapter = true)
data class OsRule(
    val name: String? = null,
    val arch: String? = null
)

@JsonClass(generateAdapter = true)
data class AssetIndexFile(
    val objects: Map<String, AssetObject> = emptyMap()
)

@JsonClass(generateAdapter = true)
data class AssetObject(
    val hash: String,
    val size: Long
) {
    val downloadUrl: String
        get() {
            val prefix = hash.take(2)
            return "https://resources.download.minecraft.net/$prefix/$hash"
        }
}
