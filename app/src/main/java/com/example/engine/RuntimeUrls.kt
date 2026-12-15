package com.example.engine

import android.os.Build

data class VirtualWinPackageSpec(
    val abiFolder: String,
    val archiveName: String,
    val downloadUrl: String,
    val requiresBox64: Boolean,
    val description: String
)

/**
 * Configurable download endpoints for the stripped headless **Virtual Windows Environment
 * (Mojo Style)** containing Wine + Box64 (on ARM64) + Windows OpenJDK (`javaw.exe`).
 *
 * Packages are fetched on-demand into `filesDir/virtual_win_env/` so the APK stays under 15MB.
 */
object RuntimeUrls {

    const val VIRTUAL_ENV_RELEASES_URL =
        "https://github.com/afgsggg1577-del/kngoLauncher/releases"

    const val ARM64_VIRTUAL_WIN_ENV_URL =
        "https://github.com/afgsggg1577-del/kngoLauncher/releases/download/virtual-win-env-v1/kngo-winenv-wine-box64-arm64.tar.xz"

    const val X86_64_VIRTUAL_WIN_ENV_URL =
        "https://github.com/afgsggg1577-del/kngoLauncher/releases/download/virtual-win-env-v1/kngo-winenv-wine-x86_64.tar.xz"

    const val USER_AGENT = "kngoLauncher-v3.1"

    fun detectPrimaryAbi(): String =
        Build.SUPPORTED_ABIS?.firstOrNull()?.takeIf { it.isNotBlank() } ?: "arm64-v8a"

    fun normalizeAbiFolder(rawAbi: String = detectPrimaryAbi()): String {
        val lower = rawAbi.lowercase()
        return when {
            lower.contains("arm64") || lower.contains("aarch64") -> "arm64-v8a"
            lower.contains("x86_64") || lower.contains("amd64") -> "x86_64"
            lower.contains("armeabi") || lower == "arm" || lower.contains("arm32") -> "armeabi-v7a"
            lower.contains("x86") || lower.contains("i386") || lower.contains("i686") -> "x86"
            else -> rawAbi
        }
    }

    fun isVirtualWinSupportedAbi(rawAbi: String = detectPrimaryAbi()): Boolean {
        val normalized = normalizeAbiFolder(rawAbi)
        return normalized == "arm64-v8a" || normalized == "x86_64"
    }

    fun resolvePackageForAbi(rawAbi: String = detectPrimaryAbi()): VirtualWinPackageSpec? {
        return when (normalizeAbiFolder(rawAbi)) {
            "arm64-v8a" -> VirtualWinPackageSpec(
                abiFolder = "arm64-v8a",
                archiveName = "kngo-winenv-wine-box64-arm64.tar.xz",
                downloadUrl = ARM64_VIRTUAL_WIN_ENV_URL,
                requiresBox64 = true,
                description = "Headless Wine + Box64 + Windows OpenJDK (ARM64)"
            )

            "x86_64" -> VirtualWinPackageSpec(
                abiFolder = "x86_64",
                archiveName = "kngo-winenv-wine-x86_64.tar.xz",
                downloadUrl = X86_64_VIRTUAL_WIN_ENV_URL,
                requiresBox64 = false,
                description = "Headless Native Wine + Windows OpenJDK (x86_64)"
            )

            else -> null
        }
    }
}
