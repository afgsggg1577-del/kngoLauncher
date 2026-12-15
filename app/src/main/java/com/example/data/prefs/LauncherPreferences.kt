package com.example.data.prefs

import android.content.Context
import android.content.SharedPreferences
import com.example.data.model.ExecutionBackend
import com.example.data.model.GcPreset
import com.example.data.model.JvmRuntime
import com.example.data.model.LauncherSettings
import com.example.data.model.RendererBackend

class LauncherPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun ensureDefaultRamForDevice(totalDeviceRamMb: Int) {
        if (!prefs.contains(KEY_RAM_MB)) {
            val recommended = when {
                totalDeviceRamMb <= 2200 -> 768
                totalDeviceRamMb <= 3200 -> 1024
                else -> 1536
            }
            prefs.edit().putInt(KEY_RAM_MB, recommended).apply()
        }
    }

    fun getSelectedVersionId(): String? = prefs.getString(KEY_SELECTED_VERSION, null)

    fun setSelectedVersionId(versionId: String) {
        prefs.edit().putString(KEY_SELECTED_VERSION, versionId).apply()
    }

    fun getSettings(): LauncherSettings {
        val ramMb = prefs.getInt(KEY_RAM_MB, 1024).coerceIn(512, 2048)
        val gcName = prefs.getString(KEY_GC_PRESET, GcPreset.LOW_RAM_G1GC.name)
        val gcPreset = runCatching { GcPreset.valueOf(gcName ?: "") }
            .getOrDefault(GcPreset.LOW_RAM_G1GC)
        val rendererName = prefs.getString(KEY_RENDERER, RendererBackend.GL4ES.name)
        val renderer = runCatching { RendererBackend.valueOf(rendererName ?: "") }
            .getOrDefault(RendererBackend.GL4ES)
        val javaOverrideName = prefs.getString(KEY_JAVA_OVERRIDE, null)
        val javaOverride = javaOverrideName?.let { name ->
            runCatching { JvmRuntime.valueOf(name) }.getOrNull()
        }
        val executionBackend = ExecutionBackend.fromPrefValue(
            prefs.getString(KEY_EXECUTION_BACKEND, ExecutionBackend.NATIVE_ANDROID.prefValue)
        )
        return LauncherSettings(
            allocatedRamMb = ramMb,
            gcPreset = gcPreset,
            renderer = renderer,
            killLauncherOnLaunch = prefs.getBoolean(KEY_KILL_LAUNCHER, true),
            customJvmArgs = prefs.getString(KEY_CUSTOM_JVM_ARGS, "") ?: "",
            controlOpacity = prefs.getFloat(KEY_CONTROL_OPACITY, 0.72f),
            controlScale = prefs.getFloat(KEY_CONTROL_SCALE, 1.0f),
            resolutionScale = prefs.getFloat(KEY_RESOLUTION_SCALE, 1.0f).coerceIn(0.50f, 1.0f),
            javaRuntimeOverride = javaOverride,
            isUltraLowEndModeEnabled = prefs.getBoolean(KEY_ULTRA_LOW_END_MODE, false),
            executionBackend = executionBackend
        )
    }

    fun saveSettings(settings: LauncherSettings) {
        prefs.edit()
            .putInt(KEY_RAM_MB, settings.allocatedRamMb.coerceIn(512, 2048))
            .putString(KEY_GC_PRESET, settings.gcPreset.name)
            .putString(KEY_RENDERER, settings.renderer.name)
            .putBoolean(KEY_KILL_LAUNCHER, settings.killLauncherOnLaunch)
            .putString(KEY_CUSTOM_JVM_ARGS, settings.customJvmArgs.trim())
            .putFloat(KEY_CONTROL_OPACITY, settings.controlOpacity.coerceIn(0.25f, 1.0f))
            .putFloat(KEY_CONTROL_SCALE, settings.controlScale.coerceIn(0.75f, 1.4f))
            .putFloat(KEY_RESOLUTION_SCALE, settings.resolutionScale.coerceIn(0.50f, 1.0f))
            .putString(KEY_JAVA_OVERRIDE, settings.javaRuntimeOverride?.name)
            .putBoolean(KEY_ULTRA_LOW_END_MODE, settings.isUltraLowEndModeEnabled)
            .putString(KEY_EXECUTION_BACKEND, settings.executionBackend.prefValue)
            .apply()
    }

    fun savePreUltraLowRamMb(ramMb: Int) {
        prefs.edit().putInt(KEY_PRE_ULTRA_LOW_RAM_MB, ramMb.coerceIn(512, 2048)).apply()
    }

    fun getPreUltraLowRamMb(): Int =
        prefs.getInt(KEY_PRE_ULTRA_LOW_RAM_MB, DEFAULT_RESTORE_RAM_MB).coerceIn(512, 2048)

    fun saveButtonPosition(buttonId: String, xFraction: Float, yFraction: Float) {
        prefs.edit()
            .putFloat("btn_${buttonId}_x", xFraction.coerceIn(0f, 0.95f))
            .putFloat("btn_${buttonId}_y", yFraction.coerceIn(0f, 0.92f))
            .apply()
    }

    fun getButtonPosition(buttonId: String, defaultX: Float, defaultY: Float): Pair<Float, Float> {
        val x = prefs.getFloat("btn_${buttonId}_x", defaultX)
        val y = prefs.getFloat("btn_${buttonId}_y", defaultY)
        return x to y
    }

    fun resetButtonPositions(buttonIds: List<String>) {
        val editor = prefs.edit()
        buttonIds.forEach { id ->
            editor.remove("btn_${id}_x").remove("btn_${id}_y")
        }
        editor.apply()
    }

    fun hasAttemptedV3ComponentBootstrap(): Boolean =
        prefs.getBoolean(KEY_V3_COMPONENT_BOOTSTRAP, false)

    fun markV3ComponentBootstrapAttempted() {
        prefs.edit().putBoolean(KEY_V3_COMPONENT_BOOTSTRAP, true).apply()
    }

    fun getMenuOrientation(): String {
        val stored = prefs.getString(KEY_MENU_ORIENTATION, null)
        if (stored == ORIENTATION_LANDSCAPE || stored == ORIENTATION_PORTRAIT) {
            return stored
        }
        return if (prefs.getBoolean(KEY_MAIN_ORIENTATION_LANDSCAPE, false)) {
            ORIENTATION_LANDSCAPE
        } else {
            ORIENTATION_PORTRAIT
        }
    }

    fun setMenuOrientation(orientation: String) {
        val normalized = if (orientation == ORIENTATION_LANDSCAPE) {
            ORIENTATION_LANDSCAPE
        } else {
            ORIENTATION_PORTRAIT
        }
        prefs.edit()
            .putString(KEY_MENU_ORIENTATION, normalized)
            .putBoolean(KEY_MAIN_ORIENTATION_LANDSCAPE, normalized == ORIENTATION_LANDSCAPE)
            .apply()
    }

    fun isLandscapeMainScreen(): Boolean =
        getMenuOrientation() == ORIENTATION_LANDSCAPE

    fun setLandscapeMainScreen(landscape: Boolean) {
        setMenuOrientation(if (landscape) ORIENTATION_LANDSCAPE else ORIENTATION_PORTRAIT)
    }

    companion object {
        private const val PREFS_NAME = "kngolauncher_prefs"
        private const val KEY_SELECTED_VERSION = "selected_version"
        private const val KEY_RAM_MB = "ram_mb"
        private const val KEY_GC_PRESET = "gc_preset"
        private const val KEY_RENDERER = "renderer"
        private const val KEY_KILL_LAUNCHER = "kill_launcher"
        private const val KEY_CUSTOM_JVM_ARGS = "custom_jvm_args"
        private const val KEY_CONTROL_OPACITY = "control_opacity"
        private const val KEY_CONTROL_SCALE = "control_scale"
        private const val KEY_RESOLUTION_SCALE = "resolution_scale"
        private const val KEY_JAVA_OVERRIDE = "java_runtime_override"
        const val KEY_ULTRA_LOW_END_MODE = "isUltraLowEndModeEnabled"
        private const val KEY_PRE_ULTRA_LOW_RAM_MB = "pre_ultra_low_ram_mb"
        private const val KEY_V3_COMPONENT_BOOTSTRAP = "v3_component_bootstrap_attempted"
        private const val KEY_MAIN_ORIENTATION_LANDSCAPE = "main_orientation_landscape"
        const val KEY_MENU_ORIENTATION = "menu_orientation"
        const val KEY_EXECUTION_BACKEND = "execution_backend"
        const val ORIENTATION_PORTRAIT = "portrait"
        const val ORIENTATION_LANDSCAPE = "landscape"
        const val DEFAULT_RESTORE_RAM_MB = 1024
    }
}
