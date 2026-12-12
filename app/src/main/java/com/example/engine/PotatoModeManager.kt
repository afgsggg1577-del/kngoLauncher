package com.example.engine

import android.content.Context
import java.io.File

/**
 * Completely offline, zero-download local optimizer for 1GB RAM Android devices.
 * Updates `<minecraftDir>/options.txt` in-place while preserving custom keybinds,
 * audio sliders, and unrelated player preferences.
 */
object PotatoModeManager {

    const val ULTRA_LOW_XMX_MB = 600
    const val ULTRA_LOW_XMS_MB = 256
    const val ULTRA_LOW_RESOLUTION_SCALE = 0.50f
    const val NORMAL_RESOLUTION_SCALE = 1.0f

    val ULTRA_LOW_OPTIONS: Map<String, String> = linkedMapOf(
        "renderDistance" to "2",
        "simulationDistance" to "5",
        "graphicsMode" to "0",
        "clouds" to "false",
        "particles" to "2",
        "entityShadows" to "false",
        "mipmapLevels" to "0",
        "enableVsync" to "false",
        "biomeBlendRadius" to "0"
    )

    val BALANCED_DEFAULT_OPTIONS: Map<String, String> = linkedMapOf(
        "renderDistance" to "6",
        "graphicsMode" to "1",
        "particles" to "0",
        "mipmapLevels" to "2"
    )

    fun resolveTargetMinecraftDirs(context: Context, selectedVersionId: String?): List<File> {
        val mcDir = VersionInstaller.resolveMinecraftDir(context)
        val targets = LinkedHashSet<File>()
        targets.add(mcDir)

        val activeId = selectedVersionId?.trim().orEmpty()
        if (activeId.isNotEmpty()) {
            val legacyInstanceDir = File(context.filesDir, "instances/$activeId")
            if (legacyInstanceDir.exists()) {
                targets.add(legacyInstanceDir)
            }
        }
        return targets.toList()
    }

    fun applyUltraLowEndTweaks(context: Context, selectedVersionId: String?): List<File> {
        val updatedFiles = mutableListOf<File>()
        resolveTargetMinecraftDirs(context, selectedVersionId).forEach { dir ->
            updatedFiles.add(applyUltraLowEndOptionsTxt(dir))
        }
        return updatedFiles
    }

    fun restoreBalancedTweaks(context: Context, selectedVersionId: String?): List<File> {
        val updatedFiles = mutableListOf<File>()
        resolveTargetMinecraftDirs(context, selectedVersionId).forEach { dir ->
            updatedFiles.add(restoreBalancedOptionsTxt(dir))
        }
        return updatedFiles
    }

    fun applyUltraLowEndOptionsTxt(minecraftDir: File): File =
        updateOptionsTxt(minecraftDir, ULTRA_LOW_OPTIONS)

    fun restoreBalancedOptionsTxt(minecraftDir: File): File =
        updateOptionsTxt(minecraftDir, BALANCED_DEFAULT_OPTIONS)

    /**
     * Safely parses `<minecraftDir>/options.txt` (creating directory & file if missing),
     * updates only the specified keys in-place, appends missing keys, and keeps all
     * existing keybinds, sound volumes, and custom lines untouched.
     */
    fun updateOptionsTxt(minecraftDir: File, overrides: Map<String, String>): File {
        if (!minecraftDir.exists()) {
            minecraftDir.mkdirs()
        }
        val optionsFile = File(minecraftDir, "options.txt")
        val existingLines = if (optionsFile.exists()) {
            runCatching { optionsFile.readLines() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val updatedKeys = HashSet<String>(overrides.size)
        val resultLines = ArrayList<String>(existingLines.size + overrides.size)

        for (rawLine in existingLines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                continue
            }
            val colonIdx = rawLine.indexOf(':')
            if (colonIdx <= 0) {
                resultLines.add(rawLine)
                continue
            }
            val key = rawLine.substring(0, colonIdx).trim()
            val overrideValue = overrides[key]
            if (overrideValue != null) {
                if (updatedKeys.add(key)) {
                    resultLines.add("$key:$overrideValue")
                }
            } else {
                resultLines.add(rawLine)
            }
        }

        for ((key, value) in overrides) {
            if (!updatedKeys.contains(key)) {
                resultLines.add("$key:$value")
            }
        }

        val content = if (resultLines.isEmpty()) {
            ""
        } else {
            resultLines.joinToString(separator = "\n", postfix = "\n")
        }
        optionsFile.writeText(content)
        return optionsFile
    }
}
