package com.example.data.prefs

import android.content.Context
import android.content.SharedPreferences
import com.example.ui.game.TouchButtonModel

/**
 * Fast, low-footprint SharedPreferences manager for persisting custom HUD button
 * coordinates, individual sizes, global scale, and opacity without database overhead.
 */
class TouchControlPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadLayout(): List<TouchButtonModel> {
        val defaults = TouchButtonModel.defaultLayout()
        defaults.forEach { btn ->
            btn.xFraction = prefs.getFloat(keyX(btn.id), btn.xFraction).coerceIn(0f, 0.94f)
            btn.yFraction = prefs.getFloat(keyY(btn.id), btn.yFraction).coerceIn(0f, 0.90f)
            btn.widthDp = prefs.getFloat(keyW(btn.id), btn.widthDp).coerceIn(32f, 128f)
            btn.heightDp = prefs.getFloat(keyH(btn.id), btn.heightDp).coerceIn(32f, 128f)
        }
        return defaults
    }

    fun saveLayout(buttons: List<TouchButtonModel>) {
        val editor = prefs.edit()
        buttons.forEach { btn ->
            editor.putFloat(keyX(btn.id), btn.xFraction.coerceIn(0f, 0.94f))
            editor.putFloat(keyY(btn.id), btn.yFraction.coerceIn(0f, 0.90f))
            editor.putFloat(keyW(btn.id), btn.widthDp.coerceIn(32f, 128f))
            editor.putFloat(keyH(btn.id), btn.heightDp.coerceIn(32f, 128f))
        }
        editor.apply()
    }

    fun saveButton(btn: TouchButtonModel) {
        prefs.edit()
            .putFloat(keyX(btn.id), btn.xFraction.coerceIn(0f, 0.94f))
            .putFloat(keyY(btn.id), btn.yFraction.coerceIn(0f, 0.90f))
            .putFloat(keyW(btn.id), btn.widthDp.coerceIn(32f, 128f))
            .putFloat(keyH(btn.id), btn.heightDp.coerceIn(32f, 128f))
            .apply()
    }

    fun resetLayout(buttons: List<TouchButtonModel>) {
        val editor = prefs.edit()
        buttons.forEach { btn ->
            editor.remove(keyX(btn.id))
                .remove(keyY(btn.id))
                .remove(keyW(btn.id))
                .remove(keyH(btn.id))
        }
        editor.remove(KEY_GLOBAL_OPACITY)
        editor.remove(KEY_GLOBAL_SCALE)
        editor.apply()
    }

    fun getOpacity(fallback: Float = 0.72f): Float =
        prefs.getFloat(KEY_GLOBAL_OPACITY, fallback).coerceIn(0.20f, 1.0f)

    fun saveOpacity(opacity: Float) {
        prefs.edit().putFloat(KEY_GLOBAL_OPACITY, opacity.coerceIn(0.20f, 1.0f)).apply()
    }

    fun getScale(fallback: Float = 1.0f): Float =
        prefs.getFloat(KEY_GLOBAL_SCALE, fallback).coerceIn(0.70f, 1.45f)

    fun saveScale(scale: Float) {
        prefs.edit().putFloat(KEY_GLOBAL_SCALE, scale.coerceIn(0.70f, 1.45f)).apply()
    }

    private fun keyX(id: String) = "hud_${id}_x"
    private fun keyY(id: String) = "hud_${id}_y"
    private fun keyW(id: String) = "hud_${id}_w"
    private fun keyH(id: String) = "hud_${id}_h"

    companion object {
        private const val PREFS_NAME = "kngolauncher_touch_hud"
        private const val KEY_GLOBAL_OPACITY = "hud_global_opacity"
        private const val KEY_GLOBAL_SCALE = "hud_global_scale"
    }
}
