package com.example.data.model

import com.squareup.moshi.FromJson
import com.squareup.moshi.JsonClass
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.ToJson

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
    val complianceLevel: Int? = null,
    val modloader: String? = null
) {
    val category: VersionCategory
        get() = VersionCategory.fromApiType(type)

    val shortReleaseDate: String
        get() = releaseTime.substringBefore('T')

    val modloaderTag: String?
        get() = when {
            !modloader.isNullOrBlank() -> modloader.uppercase()
            type.equals("fabric", ignoreCase = true) ||
                id.contains("fabric-loader", ignoreCase = true) -> "FABRIC"
            type.equals("forge", ignoreCase = true) ||
                id.contains("-forge-", ignoreCase = true) ||
                id.startsWith("forge-", ignoreCase = true) -> "FORGE"
            else -> null
        }
}

sealed class VersionArgItem {
    data class Literal(val value: String) : VersionArgItem()
    data class Conditional(
        val rules: List<LibraryRule>,
        val values: List<String>
    ) : VersionArgItem()
}

class VersionArgItemAdapter {
    @FromJson
    fun fromJson(reader: JsonReader): VersionArgItem {
        return when (reader.peek()) {
            JsonReader.Token.STRING -> VersionArgItem.Literal(reader.nextString())
            JsonReader.Token.BEGIN_OBJECT -> {
                val rules = mutableListOf<LibraryRule>()
                val values = mutableListOf<String>()
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "rules" -> {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                var action = "allow"
                                var osName: String? = null
                                var osArch: String? = null
                                var features: Map<String, Boolean>? = null
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "action" -> action = reader.nextString()
                                        "os" -> {
                                            reader.beginObject()
                                            while (reader.hasNext()) {
                                                when (reader.nextName()) {
                                                    "name" -> osName = reader.nextString()
                                                    "arch" -> osArch = reader.nextString()
                                                    else -> reader.skipValue()
                                                }
                                            }
                                            reader.endObject()
                                        }
                                        "features" -> {
                                            val map = linkedMapOf<String, Boolean>()
                                            reader.beginObject()
                                            while (reader.hasNext()) {
                                                val k = reader.nextName()
                                                val v = if (reader.peek() == JsonReader.Token.BOOLEAN) {
                                                    reader.nextBoolean()
                                                } else {
                                                    reader.skipValue()
                                                    false
                                                }
                                                map[k] = v
                                            }
                                            reader.endObject()
                                            features = map
                                        }
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                                rules.add(
                                    LibraryRule(
                                        action = action,
                                        os = if (osName != null || osArch != null) OsRule(osName, osArch) else null,
                                        features = features
                                    )
                                )
                            }
                            reader.endArray()
                        }
                        "value" -> {
                            when (reader.peek()) {
                                JsonReader.Token.STRING -> values.add(reader.nextString())
                                JsonReader.Token.BEGIN_ARRAY -> {
                                    reader.beginArray()
                                    while (reader.hasNext()) {
                                        if (reader.peek() == JsonReader.Token.STRING) {
                                            values.add(reader.nextString())
                                        } else {
                                            reader.skipValue()
                                        }
                                    }
                                    reader.endArray()
                                }
                                else -> reader.skipValue()
                            }
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                VersionArgItem.Conditional(rules = rules, values = values)
            }
            else -> {
                reader.skipValue()
                VersionArgItem.Literal("")
            }
        }
    }

    @ToJson
    fun toJson(writer: JsonWriter, item: VersionArgItem) {
        when (item) {
            is VersionArgItem.Literal -> writer.value(item.value)
            is VersionArgItem.Conditional -> {
                writer.beginObject()
                writer.name("rules").beginArray()
                item.rules.forEach { rule ->
                    writer.beginObject()
                    writer.name("action").value(rule.action)
                    rule.os?.let { os ->
                        writer.name("os").beginObject()
                        os.name?.let { writer.name("name").value(it) }
                        os.arch?.let { writer.name("arch").value(it) }
                        writer.endObject()
                    }
                    rule.features?.let { feat ->
                        writer.name("features").beginObject()
                        feat.forEach { (k, v) -> writer.name(k).value(v) }
                        writer.endObject()
                    }
                    writer.endObject()
                }
                writer.endArray()
                writer.name("value").beginArray()
                item.values.forEach { writer.value(it) }
                writer.endArray()
                writer.endObject()
            }
        }
    }
}

@JsonClass(generateAdapter = true)
data class VersionArguments(
    val game: List<VersionArgItem> = emptyList(),
    val jvm: List<VersionArgItem> = emptyList()
)

@JsonClass(generateAdapter = true)
data class VersionDetail(
    val id: String,
    val type: String = "release",
    val inheritsFrom: String? = null,
    val mainClass: String = "net.minecraft.client.main.Main",
    val assets: String? = null,
    val assetIndex: AssetIndexInfo? = null,
    val downloads: VersionDownloads? = null,
    val javaVersion: JavaVersionInfo? = null,
    val libraries: List<LibraryEntry> = emptyList(),
    val minecraftArguments: String? = null,
    val arguments: VersionArguments? = null,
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
    val url: String? = null,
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
    val os: OsRule? = null,
    val features: Map<String, Boolean>? = null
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
