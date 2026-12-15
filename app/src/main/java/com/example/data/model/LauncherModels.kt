package com.example.data.model

import java.io.Serializable

enum class JvmRuntime(
    val majorVersion: Int,
    val displayName: String,
    val directoryName: String
) {
    JAVA_8(8, "JRE 8 (Legacy / Beta)", "jre-8"),
    JAVA_17(17, "JRE 17 (1.17 – 1.20.4)", "jre-17"),
    JAVA_21(21, "JRE 21 (1.20.5+ / Latest)", "jre-21");

    companion object {
        fun forVersion(versionId: String, type: String, manifestJavaMajor: Int?): JvmRuntime =
            com.example.engine.JavaRuntimeManager.selectRuntimeForVersion(
                versionId = versionId,
                versionType = type,
                manifestJavaMajor = manifestJavaMajor
            )
    }
}

enum class GcPreset(val label: String, val description: String) {
    LOW_RAM_G1GC(
        "Low-RAM G1GC (Recommended)",
        "Balanced pauses & bounded heap regions for 2GB–4GB phones"
    ),
    SHENANDOAH_LOW_LATENCY(
        "Shenandoah Compact",
        "Ultra-low stutter GC for 4GB+ devices (JRE 17/21)"
    ),
    SERIAL_ULTRA_LOW(
        "SerialGC (512MB–768MB)",
        "Minimal GC thread overhead for 2GB phones & Old Beta"
    )
}

enum class RendererBackend(
    val label: String,
    val libName: String,
    val glesVersion: String
) {
    GL4ES("GL4ES (OpenGL 2.1 → GLES 2/3)", "libgl4es_114.so", "2"),
    ANGLE("ANGLE (OpenGL → Vulkan/GLES 3)", "libEGL_angle.so", "3"),
    ZINK("Zink (Mesa Vulkan)", "libzink_dri.so", "3")
}

enum class ExecutionBackend(
    val prefValue: String,
    val label: String,
    val shortDescription: String
) {
    NATIVE_ANDROID(
        prefValue = "native_android",
        label = "Native Android Runtime (Default)",
        shortDescription = "Direct JNI execution via libjvm.so + GL4ES (best for 1GB–2GB RAM devices)"
    ),
    VIRTUAL_WINDOWS_MOJO(
        prefValue = "virtual_windows_mojo",
        label = "Virtual Windows Env (Mojo Style)",
        shortDescription = "Lightweight headless Wine + Box64 running Windows OpenJDK (javaw.exe)"
    );

    companion object {
        fun fromPrefValue(raw: String?): ExecutionBackend {
            if (raw.isNullOrBlank()) return NATIVE_ANDROID
            return entries.firstOrNull {
                it.prefValue.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true)
            } ?: NATIVE_ANDROID
        }
    }
}

data class LauncherSettings(
    val allocatedRamMb: Int,
    val gcPreset: GcPreset,
    val renderer: RendererBackend,
    val killLauncherOnLaunch: Boolean,
    val customJvmArgs: String,
    val controlOpacity: Float,
    val controlScale: Float,
    val resolutionScale: Float = 1.0f,
    val javaRuntimeOverride: JvmRuntime? = null,
    val isUltraLowEndModeEnabled: Boolean = false,
    val executionBackend: ExecutionBackend = ExecutionBackend.NATIVE_ANDROID
) : Serializable

data class DownloadProgress(
    val isDownloading: Boolean = false,
    val currentFileName: String = "",
    val completedFiles: Int = 0,
    val totalFiles: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val statusMessage: String = ""
) {
    val percent: Int
        get() = when {
            totalBytes > 0L -> ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            totalFiles > 0 -> ((completedFiles * 100) / totalFiles).coerceIn(0, 100)
            else -> 0
        }
}

data class TouchButtonPosition(
    val id: String,
    val xFraction: Float,
    val yFraction: Float
)
