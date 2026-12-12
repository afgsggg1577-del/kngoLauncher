package com.example.ui.game

import android.content.Context
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.example.R
import com.example.data.prefs.LauncherPreferences
import com.example.data.prefs.TouchControlPrefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types

enum class ControlPreset(
    val id: String,
    val displayName: String,
    val description: String,
    val defaultScale: Float,
    val defaultOpacity: Float
) {
    SURVIVAL(
        id = "survival",
        displayName = "Survival (Default)",
        description = "Balanced WASD, Jump, Sneak, Attack/Use, Inventory, Chat & Hotbar 1–9",
        defaultScale = 1.0f,
        defaultOpacity = 0.72f
    ),
    PVP_PRO(
        id = "pvp_pro",
        displayName = "PvP Pro",
        description = "3-finger claw oversized Attack/Use, Toggle Sprint, F5 & Quick Hotbar",
        defaultScale = 1.0f,
        defaultOpacity = 0.78f
    ),
    MINIMAL(
        id = "minimal",
        displayName = "Minimal (Compact)",
        description = "Essential controls only (WASD, Jump, Attack, Use, Inventory) • 80% scale, 45% opacity",
        defaultScale = 0.8f,
        defaultOpacity = 0.45f
    );

    companion object {
        fun fromId(id: String?): ControlPreset =
            entries.firstOrNull { it.id == id } ?: SURVIVAL
    }
}

data class NormalizedButtonSpec(
    val id: String,
    val label: String,
    val actionType: TouchActionType,
    val glfwCode: Int,
    val xPercent: Float,
    val yPercent: Float,
    val widthPercent: Float,
    val heightPercent: Float,
    val widthIsScreenRatio: Boolean = false
) {
    fun toTouchButtonModel(): TouchButtonModel = TouchButtonModel(
        id = id,
        label = label,
        actionType = actionType,
        glfwCode = glfwCode,
        xFraction = xPercent.coerceIn(0f, 1f),
        yFraction = yPercent.coerceIn(0f, 1f),
        widthDp = if (widthIsScreenRatio) 36f else (widthPercent * 360f).coerceIn(36f, 128f),
        heightDp = (heightPercent * 360f).coerceIn(32f, 128f),
        relWidth = widthPercent,
        relHeight = heightPercent,
        widthIsScreenRatio = widthIsScreenRatio
    )
}

@JsonClass(generateAdapter = true)
data class SerializedTouchButton(
    val id: String,
    val label: String,
    val actionType: String,
    val glfwCode: Int,
    val xPercent: Float,
    val yPercent: Float,
    val widthDp: Float,
    val heightDp: Float,
    val relWidth: Float = 0f,
    val relHeight: Float = 0f,
    val widthIsScreenRatio: Boolean = false
)

/**
 * Screen-independent normalized control layout engine & flat dark preset selector.
 * Manages Survival (Default), PvP Pro, and Minimal (Compact) presets,
 * custom-layout overwrite protection (`hasCustomControlModifications`), and SharedPreferences persistence.
 */
object ControlPresetManager {

    private const val COLOR_TEXT_PRIMARY = 0xFFF1F3F5.toInt()
    private const val COLOR_TEXT_SECONDARY = 0xFF9BA1A6.toInt()
    private const val COLOR_EMERALD = 0xFF1BD96A.toInt()
    private const val COLOR_SURFACE = 0xFF1A1D21.toInt()

    private val moshi: Moshi by lazy { Moshi.Builder().build() }
    private val buttonListAdapter: JsonAdapter<List<SerializedTouchButton>> by lazy {
        val listType = Types.newParameterizedType(List::class.java, SerializedTouchButton::class.java)
        moshi.adapter(listType)
    }

    fun getActivePreset(context: Context): ControlPreset {
        val id = TouchControlPrefs(context).getActivePresetId()
        return ControlPreset.fromId(id)
    }

    fun getActivePresetLabel(context: Context): String {
        val prefs = TouchControlPrefs(context)
        val preset = ControlPreset.fromId(prefs.getActivePresetId())
        return if (prefs.hasCustomControlModifications()) {
            "${preset.displayName} (Modified)"
        } else {
            preset.displayName
        }
    }

    fun hasCustomControlModifications(context: Context): Boolean =
        TouchControlPrefs(context).hasCustomControlModifications()

    fun presetSpecs(preset: ControlPreset): List<NormalizedButtonSpec> = when (preset) {
        ControlPreset.SURVIVAL -> buildSurvivalSpecs()
        ControlPreset.PVP_PRO -> buildPvpProSpecs()
        ControlPreset.MINIMAL -> buildMinimalSpecs()
    }

    fun presetButtons(preset: ControlPreset): List<TouchButtonModel> =
        presetSpecs(preset).map { it.toTouchButtonModel() }

    fun serializeButtons(buttons: List<TouchButtonModel>): String {
        val dtoList = buttons.map { btn ->
            SerializedTouchButton(
                id = btn.id,
                label = btn.label,
                actionType = btn.actionType.name,
                glfwCode = btn.glfwCode,
                xPercent = btn.xFraction.coerceIn(0f, 1f),
                yPercent = btn.yFraction.coerceIn(0f, 1f),
                widthDp = btn.widthDp,
                heightDp = btn.heightDp,
                relWidth = btn.relWidth,
                relHeight = btn.relHeight,
                widthIsScreenRatio = btn.widthIsScreenRatio
            )
        }
        return buttonListAdapter.toJson(dtoList)
    }

    fun deserializeButtons(json: String): List<TouchButtonModel> {
        if (json.isBlank()) return emptyList()
        return runCatching {
            val parsed = buttonListAdapter.fromJson(json).orEmpty()
            parsed.mapNotNull { dto ->
                val action = runCatching { TouchActionType.valueOf(dto.actionType) }.getOrNull()
                    ?: return@mapNotNull null
                TouchButtonModel(
                    id = dto.id,
                    label = dto.label,
                    actionType = action,
                    glfwCode = dto.glfwCode,
                    xFraction = dto.xPercent.coerceIn(0f, 1f),
                    yFraction = dto.yPercent.coerceIn(0f, 1f),
                    widthDp = dto.widthDp.coerceIn(28f, 144f),
                    heightDp = dto.heightDp.coerceIn(28f, 144f),
                    relWidth = dto.relWidth.coerceIn(0f, 0.5f),
                    relHeight = dto.relHeight.coerceIn(0f, 0.5f),
                    widthIsScreenRatio = dto.widthIsScreenRatio
                )
            }
        }.getOrDefault(emptyList())
    }

    fun applyPresetImmediately(
        context: Context,
        preset: ControlPreset,
        overlay: TouchControlOverlay? = null,
        syncLauncherSettings: Boolean = true
    ): List<TouchButtonModel> {
        val buttons = presetButtons(preset)
        TouchControlPrefs(context).savePresetLayout(
            preset = preset,
            buttons = buttons,
            opacity = preset.defaultOpacity,
            scale = preset.defaultScale
        )
        if (syncLauncherSettings) {
            val launcherPrefs = LauncherPreferences(context)
            val current = launcherPrefs.getSettings()
            launcherPrefs.saveSettings(
                current.copy(
                    controlOpacity = preset.defaultOpacity,
                    controlScale = preset.defaultScale
                )
            )
        }
        overlay?.loadPresetLayout(
            newButtons = buttons,
            opacity = preset.defaultOpacity,
            scale = preset.defaultScale
        )
        return buttons
    }

    fun requestApplyPreset(
        context: Context,
        preset: ControlPreset,
        overlay: TouchControlOverlay? = null,
        onPresetApplied: (ControlPreset) -> Unit
    ) {
        if (hasCustomControlModifications(context)) {
            showOverwriteConfirmationDialog(context) {
                applyPresetImmediately(context, preset, overlay)
                onPresetApplied(preset)
            }
        } else {
            applyPresetImmediately(context, preset, overlay)
            onPresetApplied(preset)
        }
    }

    fun showPresetSelectorDialog(
        context: Context,
        overlay: TouchControlOverlay? = null,
        onPresetApplied: (ControlPreset) -> Unit
    ) {
        val activePreset = getActivePreset(context)
        val density = context.resources.displayMetrics.density
        val padPx = (16 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padPx, (8 * density).toInt(), padPx, (4 * density).toInt())
        }

        val activeBanner = TextView(context).apply {
            text = "Active: ${getActivePresetLabel(context)}"
            setTextColor(COLOR_EMERALD)
            textSize = 12f
            setPadding(0, 0, 0, (10 * density).toInt())
        }
        container.addView(activeBanner)

        val radioGroup = RadioGroup(context).apply {
            orientation = RadioGroup.VERTICAL
        }

        val radioButtons = ControlPreset.entries.mapIndexed { idx, preset ->
            val rb = RadioButton(context).apply {
                id = 1000 + idx
                tag = preset
                text = "${preset.displayName}\n${preset.description}"
                setTextColor(COLOR_TEXT_PRIMARY)
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                minHeight = (56 * density).toInt()
                setPadding((8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt())
                buttonTintList = android.content.res.ColorStateList.valueOf(COLOR_EMERALD)
                setBackgroundColor(if (preset == activePreset) 0x221BD96A else COLOR_SURFACE)
            }
            radioGroup.addView(rb)
            rb
        }
        radioButtons.firstOrNull { it.tag == activePreset }?.isChecked = true
        container.addView(radioGroup)

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.touch_preset_dialog_title))
            .setView(container)
            .setPositiveButton(context.getString(R.string.btn_apply)) { dlg, _ ->
                val checked = radioGroup.findViewById<RadioButton>(radioGroup.checkedRadioButtonId)
                val chosen = (checked?.tag as? ControlPreset) ?: activePreset
                dlg.dismiss()
                requestApplyPreset(context, chosen, overlay, onPresetApplied)
            }
            .setNegativeButton(context.getString(R.string.btn_cancel), null)
            .create()

        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(COLOR_EMERALD)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(COLOR_TEXT_SECONDARY)
        }
        dialog.show()
    }

    private fun showOverwriteConfirmationDialog(
        context: Context,
        onConfirmApply: () -> Unit
    ) {
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.touch_preset_dialog_title))
            .setMessage(context.getString(R.string.touch_preset_overwrite_message))
            .setPositiveButton(context.getString(R.string.btn_apply)) { dlg, _ ->
                dlg.dismiss()
                onConfirmApply()
            }
            .setNegativeButton(context.getString(R.string.btn_cancel), null)
            .create()

        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(COLOR_EMERALD)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(COLOR_TEXT_SECONDARY)
            dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(COLOR_TEXT_PRIMARY)
        }
        dialog.show()
    }

    private fun hotbarSpecs(): List<NormalizedButtonSpec> {
        val codes = intArrayOf(
            GlfwKeys.GLFW_KEY_1, GlfwKeys.GLFW_KEY_2, GlfwKeys.GLFW_KEY_3,
            GlfwKeys.GLFW_KEY_4, GlfwKeys.GLFW_KEY_5, GlfwKeys.GLFW_KEY_6,
            GlfwKeys.GLFW_KEY_7, GlfwKeys.GLFW_KEY_8, GlfwKeys.GLFW_KEY_9
        )
        return codes.mapIndexed { index, glfwKey ->
            NormalizedButtonSpec(
                id = "key_hotbar_${index + 1}",
                label = "${index + 1}",
                actionType = TouchActionType.KEY,
                glfwCode = glfwKey,
                xPercent = 0.285f + (index * 0.045f),
                yPercent = 0.875f,
                widthPercent = 0.040f,
                heightPercent = 0.095f,
                widthIsScreenRatio = true
            )
        }
    }

    private fun buildSurvivalSpecs(): List<NormalizedButtonSpec> = buildList {
        // Top-left utility & Chat
        add(NormalizedButtonSpec("key_esc", "ESC", TouchActionType.KEY, GlfwKeys.GLFW_KEY_ESCAPE, 0.020f, 0.035f, 0.115f, 0.095f))
        add(NormalizedButtonSpec("toggle_cursor", "MOUSE", TouchActionType.TOGGLE_CURSOR_MODE, GlfwKeys.NO_CODE, 0.115f, 0.035f, 0.135f, 0.095f))
        add(NormalizedButtonSpec("key_chat", "CHAT", TouchActionType.KEY, GlfwKeys.GLFW_KEY_T, 0.220f, 0.035f, 0.115f, 0.095f))

        // Bottom-left WASD movement pad
        add(NormalizedButtonSpec("key_w", "W", TouchActionType.KEY, GlfwKeys.GLFW_KEY_W, 0.095f, 0.440f, 0.115f, 0.115f))
        add(NormalizedButtonSpec("key_a", "A", TouchActionType.KEY, GlfwKeys.GLFW_KEY_A, 0.020f, 0.590f, 0.115f, 0.115f))
        add(NormalizedButtonSpec("key_s", "S", TouchActionType.KEY, GlfwKeys.GLFW_KEY_S, 0.095f, 0.740f, 0.115f, 0.115f))
        add(NormalizedButtonSpec("key_d", "D", TouchActionType.KEY, GlfwKeys.GLFW_KEY_D, 0.170f, 0.590f, 0.115f, 0.115f))

        // Right-hand action cluster
        add(NormalizedButtonSpec("mouse_rmb", "USE", TouchActionType.MOUSE_BUTTON, GlfwKeys.GLFW_MOUSE_BUTTON_RIGHT, 0.735f, 0.340f, 0.130f, 0.125f))
        add(NormalizedButtonSpec("mouse_lmb", "ATK", TouchActionType.MOUSE_BUTTON, GlfwKeys.GLFW_MOUSE_BUTTON_LEFT, 0.860f, 0.340f, 0.145f, 0.135f))
        add(NormalizedButtonSpec("key_inv", "INV", TouchActionType.KEY, GlfwKeys.GLFW_KEY_E, 0.735f, 0.510f, 0.125f, 0.110f))
        add(NormalizedButtonSpec("key_drop", "Q", TouchActionType.KEY, GlfwKeys.GLFW_KEY_Q, 0.650f, 0.660f, 0.100f, 0.100f))
        add(NormalizedButtonSpec("key_sneak", "SNK", TouchActionType.TOGGLE_OR_HOLD_KEY, GlfwKeys.GLFW_KEY_LEFT_SHIFT, 0.745f, 0.680f, 0.120f, 0.110f))
        add(NormalizedButtonSpec("key_jump", "JMP", TouchActionType.KEY, GlfwKeys.GLFW_KEY_SPACE, 0.865f, 0.600f, 0.155f, 0.155f))

        // Bottom-center Hotbar 1-9
        addAll(hotbarSpecs())
    }

    private fun buildPvpProSpecs(): List<NormalizedButtonSpec> = buildList {
        // Top-left utility + F5 Perspective Toggle
        add(NormalizedButtonSpec("key_esc", "ESC", TouchActionType.KEY, GlfwKeys.GLFW_KEY_ESCAPE, 0.020f, 0.035f, 0.115f, 0.095f))
        add(NormalizedButtonSpec("toggle_cursor", "MOUSE", TouchActionType.TOGGLE_CURSOR_MODE, GlfwKeys.NO_CODE, 0.115f, 0.035f, 0.135f, 0.095f))
        add(NormalizedButtonSpec("key_f5", "F5", TouchActionType.KEY, GlfwKeys.GLFW_KEY_F5, 0.220f, 0.035f, 0.110f, 0.095f))

        // Dedicated Toggle Sprint above WASD
        add(NormalizedButtonSpec("key_sprint", "SPRINT", TouchActionType.TOGGLE_KEY, GlfwKeys.GLFW_KEY_LEFT_CONTROL, 0.025f, 0.250f, 0.155f, 0.105f))

        // Bottom-left WASD
        add(NormalizedButtonSpec("key_w", "W", TouchActionType.KEY, GlfwKeys.GLFW_KEY_W, 0.095f, 0.440f, 0.115f, 0.115f))
        add(NormalizedButtonSpec("key_a", "A", TouchActionType.KEY, GlfwKeys.GLFW_KEY_A, 0.020f, 0.590f, 0.115f, 0.115f))
        add(NormalizedButtonSpec("key_s", "S", TouchActionType.KEY, GlfwKeys.GLFW_KEY_S, 0.095f, 0.740f, 0.115f, 0.115f))
        add(NormalizedButtonSpec("key_d", "D", TouchActionType.KEY, GlfwKeys.GLFW_KEY_D, 0.170f, 0.590f, 0.115f, 0.115f))

        // Ergonomic oversized Attack & Use in upper-right 3-finger claw grip zone
        add(NormalizedButtonSpec("mouse_rmb", "USE", TouchActionType.MOUSE_BUTTON, GlfwKeys.GLFW_MOUSE_BUTTON_RIGHT, 0.690f, 0.130f, 0.165f, 0.165f))
        add(NormalizedButtonSpec("mouse_lmb", "ATK", TouchActionType.MOUSE_BUTTON, GlfwKeys.GLFW_MOUSE_BUTTON_LEFT, 0.835f, 0.110f, 0.185f, 0.185f))

        // Right thumb cluster
        add(NormalizedButtonSpec("key_inv", "INV", TouchActionType.KEY, GlfwKeys.GLFW_KEY_E, 0.740f, 0.430f, 0.120f, 0.105f))
        add(NormalizedButtonSpec("key_drop", "Q", TouchActionType.KEY, GlfwKeys.GLFW_KEY_Q, 0.650f, 0.610f, 0.100f, 0.100f))
        add(NormalizedButtonSpec("key_sneak", "SNK", TouchActionType.TOGGLE_OR_HOLD_KEY, GlfwKeys.GLFW_KEY_LEFT_SHIFT, 0.745f, 0.650f, 0.120f, 0.110f))
        add(NormalizedButtonSpec("key_jump", "JMP", TouchActionType.KEY, GlfwKeys.GLFW_KEY_SPACE, 0.860f, 0.570f, 0.160f, 0.160f))

        // Quick Hotbar access 1-9
        addAll(hotbarSpecs())
    }

    private fun buildMinimalSpecs(): List<NormalizedButtonSpec> = listOf(
        // Essential WASD only
        NormalizedButtonSpec("key_w", "W", TouchActionType.KEY, GlfwKeys.GLFW_KEY_W, 0.095f, 0.500f, 0.120f, 0.120f),
        NormalizedButtonSpec("key_a", "A", TouchActionType.KEY, GlfwKeys.GLFW_KEY_A, 0.025f, 0.640f, 0.120f, 0.120f),
        NormalizedButtonSpec("key_s", "S", TouchActionType.KEY, GlfwKeys.GLFW_KEY_S, 0.095f, 0.780f, 0.120f, 0.120f),
        NormalizedButtonSpec("key_d", "D", TouchActionType.KEY, GlfwKeys.GLFW_KEY_D, 0.165f, 0.640f, 0.120f, 0.120f),

        // Essential Attack, Use, Inventory, Jump
        NormalizedButtonSpec("mouse_rmb", "USE", TouchActionType.MOUSE_BUTTON, GlfwKeys.GLFW_MOUSE_BUTTON_RIGHT, 0.760f, 0.420f, 0.130f, 0.125f),
        NormalizedButtonSpec("mouse_lmb", "ATK", TouchActionType.MOUSE_BUTTON, GlfwKeys.GLFW_MOUSE_BUTTON_LEFT, 0.870f, 0.420f, 0.135f, 0.130f),
        NormalizedButtonSpec("key_inv", "INV", TouchActionType.KEY, GlfwKeys.GLFW_KEY_E, 0.760f, 0.660f, 0.120f, 0.110f),
        NormalizedButtonSpec("key_jump", "JMP", TouchActionType.KEY, GlfwKeys.GLFW_KEY_SPACE, 0.870f, 0.640f, 0.145f, 0.145f)
    )
}
