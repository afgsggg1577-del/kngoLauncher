package com.example.data.prefs

import android.content.Context
import android.content.SharedPreferences
import com.example.ui.game.ControlPreset
import com.example.ui.game.ControlPresetManager
import com.example.ui.game.TouchButtonModel

/**
 * Fast, low-footprint SharedPreferences manager for persisting active HUD preset ID,
 * serialized button coordinates/sizes, `hasCustomControlModifications`, global scale,
 * and global opacity without database overhead.
 */
class TouchControlPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getActivePresetId(): String =
        prefs.getString(KEY_ACTIVE_PRESET_ID, ControlPreset.SURVIVAL.id) ?: ControlPreset.SURVIVAL.id

    fun setActivePresetId(presetId: String) {
        prefs.edit().putString(KEY_ACTIVE_PRESET_ID, presetId).commit()
    }

    fun hasCustomControlModifications(): Boolean =
        prefs.getBoolean(KEY_HAS_CUSTOM_MODIFICATIONS, false)

    fun setHasCustomControlModifications(modified: Boolean) {
        prefs.edit().putBoolean(KEY_HAS_CUSTOM_MODIFICATIONS, modified).commit()
    }

    fun hasSavedOpacity(): Boolean = prefs.contains(KEY_GLOBAL_OPACITY)

    fun hasSavedScale(): Boolean = prefs.contains(KEY_GLOBAL_SCALE)

    fun loadLayout(): List<TouchButtonModel> {
        val activePreset = ControlPreset.fromId(getActivePresetId())
        val serialized = prefs.getString(KEY_SERIALIZED_BUTTONS, null)
        if (!serialized.isNullOrBlank()) {
            val decoded = ControlPresetManager.deserializeButtons(serialized)
            if (decoded.isNotEmpty()) {
                return decoded
            }
        }
        // Fallback to active preset defaults overlaid with any legacy per-button keys
        val defaults = ControlPresetManager.presetButtons(activePreset)
        defaults.forEach { btn ->
            btn.xFraction = prefs.getFloat(keyX(btn.id), btn.xFraction).coerceIn(0f, 0.96f)
            btn.yFraction = prefs.getFloat(keyY(btn.id), btn.yFraction).coerceIn(0f, 0.94f)
            if (prefs.contains(keyW(btn.id))) {
                btn.widthDp = prefs.getFloat(keyW(btn.id), btn.widthDp).coerceIn(28f, 144f)
                btn.relWidth = 0f
            }
            if (prefs.contains(keyH(btn.id))) {
                btn.heightDp = prefs.getFloat(keyH(btn.id), btn.heightDp).coerceIn(28f, 144f)
                btn.relHeight = 0f
            }
        }
        return defaults
    }

    fun saveLayout(buttons: List<TouchButtonModel>) {
        val serialized = ControlPresetManager.serializeButtons(buttons)
        val editor = prefs.edit()
        editor.putString(KEY_SERIALIZED_BUTTONS, serialized)
        buttons.forEach { btn ->
            editor.putFloat(keyX(btn.id), btn.xFraction.coerceIn(0f, 0.96f))
            editor.putFloat(keyY(btn.id), btn.yFraction.coerceIn(0f, 0.94f))
            editor.putFloat(keyW(btn.id), btn.widthDp.coerceIn(28f, 144f))
            editor.putFloat(keyH(btn.id), btn.heightDp.coerceIn(28f, 144f))
        }
        editor.commit()
    }

    fun saveButton(btn: TouchButtonModel, allButtons: List<TouchButtonModel>? = null) {
        val editor = prefs.edit()
            .putFloat(keyX(btn.id), btn.xFraction.coerceIn(0f, 0.96f))
            .putFloat(keyY(btn.id), btn.yFraction.coerceIn(0f, 0.94f))
            .putFloat(keyW(btn.id), btn.widthDp.coerceIn(28f, 144f))
            .putFloat(keyH(btn.id), btn.heightDp.coerceIn(28f, 144f))
        if (allButtons != null) {
            editor.putString(KEY_SERIALIZED_BUTTONS, ControlPresetManager.serializeButtons(allButtons))
        }
        editor.commit()
    }

    fun savePresetLayout(
        preset: ControlPreset,
        buttons: List<TouchButtonModel>,
        opacity: Float,
        scale: Float
    ) {
        val serialized = ControlPresetManager.serializeButtons(buttons)
        val editor = prefs.edit()
            .putString(KEY_ACTIVE_PRESET_ID, preset.id)
            .putString(KEY_SERIALIZED_BUTTONS, serialized)
            .putBoolean(KEY_HAS_CUSTOM_MODIFICATIONS, false)
            .putFloat(KEY_GLOBAL_OPACITY, opacity.coerceIn(0.20f, 1.0f))
            .putFloat(KEY_GLOBAL_SCALE, scale.coerceIn(0.70f, 1.45f))
        buttons.forEach { btn ->
            editor.putFloat(keyX(btn.id), btn.xFraction.coerceIn(0f, 0.96f))
            editor.putFloat(keyY(btn.id), btn.yFraction.coerceIn(0f, 0.94f))
            editor.putFloat(keyW(btn.id), btn.widthDp.coerceIn(28f, 144f))
            editor.putFloat(keyH(btn.id), btn.heightDp.coerceIn(28f, 144f))
        }
        editor.commit()
    }

    fun resetLayout(buttons: List<TouchButtonModel>) {
        val editor = prefs.edit()
        buttons.forEach { btn ->
            editor.remove(keyX(btn.id))
                .remove(keyY(btn.id))
                .remove(keyW(btn.id))
                .remove(keyH(btn.id))
        }
        editor.remove(KEY_SERIALIZED_BUTTONS)
        editor.remove(KEY_GLOBAL_OPACITY)
        editor.remove(KEY_GLOBAL_SCALE)
        editor.putString(KEY_ACTIVE_PRESET_ID, ControlPreset.SURVIVAL.id)
        editor.putBoolean(KEY_HAS_CUSTOM_MODIFICATIONS, false)
        editor.commit()
    }

    fun getOpacity(fallback: Float = 0.72f): Float =
        prefs.getFloat(KEY_GLOBAL_OPACITY, fallback).coerceIn(0.20f, 1.0f)

    fun saveOpacity(opacity: Float) {
        prefs.edit().putFloat(KEY_GLOBAL_OPACITY, opacity.coerceIn(0.20f, 1.0f)).commit()
    }

    fun getScale(fallback: Float = 1.0f): Float =
        prefs.getFloat(KEY_GLOBAL_SCALE, fallback).coerceIn(0.70f, 1.45f)

    fun saveScale(scale: Float) {
        prefs.edit().putFloat(KEY_GLOBAL_SCALE, scale.coerceIn(0.70f, 1.45f)).commit()
    }

    private fun keyX(id: String) = "hud_${id}_x"
    private fun keyY(id: String) = "hud_${id}_y"
    private fun keyW(id: String) = "hud_${id}_w"
    private fun keyH(id: String) = "hud_${id}_h"

    companion object {
        const val PREFS_NAME = "kngolauncher_touch_hud"
        const val KEY_ACTIVE_PRESET_ID = "active_control_preset_id"
        const val KEY_SERIALIZED_BUTTONS = "serialized_control_buttons"
        const val KEY_HAS_CUSTOM_MODIFICATIONS = "hasCustomControlModifications"
        private const val KEY_GLOBAL_OPACITY = "hud_global_opacity"
        private const val KEY_GLOBAL_SCALE = "hud_global_scale"
    }
}
