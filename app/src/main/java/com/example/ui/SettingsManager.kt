package com.example.ui

import android.content.Context
import android.widget.CompoundButton
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.model.LauncherSettings
import com.example.data.prefs.LauncherPreferences
import com.example.databinding.BottomSheetSettingsBinding
import com.example.engine.PotatoModeManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Manages the Ultra-Low End Mode (1GB RAM) toggle lifecycle, safe listener detachment,
 * bilingual English/Arabic confirmation dialog, SharedPreferences persistence,
 * and automatic slider lock/restoration in Settings.
 */
object SettingsManager {

    private const val COLOR_TEXT_PRIMARY = 0xFFF1F3F5.toInt()
    private const val COLOR_TEXT_SECONDARY = 0xFF9BA1A6.toInt()
    private const val COLOR_EMERALD = 0xFF1BD96A.toInt()

    fun isUltraLowEndModeEnabled(context: Context): Boolean =
        LauncherPreferences(context).getSettings().isUltraLowEndModeEnabled

    fun bindUltraLowEndSection(
        context: Context,
        binding: BottomSheetSettingsBinding,
        viewModel: LauncherViewModel
    ) {
        val currentSettings = viewModel.settings.value
        val deviceTotalRamMb = viewModel.getDeviceTotalRamMb()
        applySliderLockState(context, binding, currentSettings, deviceTotalRamMb)

        lateinit var listener: CompoundButton.OnCheckedChangeListener
        listener = CompoundButton.OnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                // Temporarily revert switch visually to OFF before showing warning dialog
                setCheckedSafely(binding.switchUltraLowEndMode, false, listener)
                showUltraLowEndWarningDialog(
                    context = context,
                    onConfirmEnable = {
                        setCheckedSafely(binding.switchUltraLowEndMode, true, listener)
                        enableUltraLowEndMode(context, binding, viewModel, deviceTotalRamMb)
                    },
                    onCancel = {
                        setCheckedSafely(binding.switchUltraLowEndMode, false, listener)
                    }
                )
            } else {
                disableUltraLowEndMode(context, binding, viewModel, deviceTotalRamMb)
            }
        }

        setCheckedSafely(
            switchView = binding.switchUltraLowEndMode,
            checked = currentSettings.isUltraLowEndModeEnabled,
            listener = listener
        )
    }

    /**
     * Detaches the OnCheckedChangeListener before updating `isChecked` programmatically,
     * then re-attaches it so reverting state never triggers recursive/duplicate dialogs.
     */
    fun setCheckedSafely(
        switchView: CompoundButton,
        checked: Boolean,
        listener: CompoundButton.OnCheckedChangeListener
    ) {
        switchView.setOnCheckedChangeListener(null)
        switchView.isChecked = checked
        switchView.setOnCheckedChangeListener(listener)
    }

    private fun showUltraLowEndWarningDialog(
        context: Context,
        onConfirmEnable: () -> Unit,
        onCancel: () -> Unit
    ) {
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.ultra_low_end_dialog_title))
            .setMessage(context.getString(R.string.ultra_low_end_dialog_message))
            .setPositiveButton(context.getString(R.string.ultra_low_end_enable)) { dlg, _ ->
                onConfirmEnable()
                dlg.dismiss()
            }
            .setNegativeButton(context.getString(R.string.ultra_low_end_cancel)) { dlg, _ ->
                onCancel()
                dlg.dismiss()
            }
            .setOnCancelListener {
                onCancel()
            }
            .create()

        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(COLOR_EMERALD)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(COLOR_TEXT_SECONDARY)
            dialog.findViewById<android.widget.TextView>(android.R.id.message)
                ?.setTextColor(COLOR_TEXT_PRIMARY)
        }
        dialog.show()
    }

    private fun enableUltraLowEndMode(
        context: Context,
        binding: BottomSheetSettingsBinding,
        viewModel: LauncherViewModel,
        deviceTotalRamMb: Int
    ) {
        val previous = viewModel.settings.value
        if (!previous.isUltraLowEndModeEnabled) {
            viewModel.prefs.savePreUltraLowRamMb(previous.allocatedRamMb)
        }

        val selectedVersionId = viewModel.selectedVersion.value?.id
            ?: viewModel.prefs.getSelectedVersionId()
        PotatoModeManager.applyUltraLowEndTweaks(context, selectedVersionId)

        viewModel.updateSettings { current ->
            current.copy(
                isUltraLowEndModeEnabled = true,
                resolutionScale = PotatoModeManager.ULTRA_LOW_RESOLUTION_SCALE
            )
        }

        applySliderLockState(context, binding, viewModel.settings.value, deviceTotalRamMb)
        Toast.makeText(
            context,
            context.getString(R.string.ultra_low_end_toast_enabled),
            Toast.LENGTH_LONG
        ).show()
    }

    private fun disableUltraLowEndMode(
        context: Context,
        binding: BottomSheetSettingsBinding,
        viewModel: LauncherViewModel,
        deviceTotalRamMb: Int
    ) {
        val restoredRamMb = viewModel.prefs.getPreUltraLowRamMb()
        val selectedVersionId = viewModel.selectedVersion.value?.id
            ?: viewModel.prefs.getSelectedVersionId()
        PotatoModeManager.restoreBalancedTweaks(context, selectedVersionId)

        viewModel.updateSettings { current ->
            current.copy(
                isUltraLowEndModeEnabled = false,
                allocatedRamMb = restoredRamMb,
                resolutionScale = PotatoModeManager.NORMAL_RESOLUTION_SCALE
            )
        }

        applySliderLockState(context, binding, viewModel.settings.value, deviceTotalRamMb)
    }

    fun applySliderLockState(
        context: Context,
        binding: BottomSheetSettingsBinding,
        settings: LauncherSettings,
        deviceTotalRamMb: Int
    ) {
        val isUltraLow = settings.isUltraLowEndModeEnabled

        binding.seekRamAllocator.isEnabled = !isUltraLow
        binding.seekResolutionScale.isEnabled = !isUltraLow
        binding.cardRamAllocator.alpha = if (isUltraLow) 0.55f else 1.0f
        binding.cardResolutionScale.alpha = if (isUltraLow) 0.55f else 1.0f

        if (isUltraLow) {
            binding.seekRamAllocator.progress =
                ((PotatoModeManager.ULTRA_LOW_XMX_MB - 512) / 64).coerceIn(0, 24)
            binding.tvRamValue.text = "${PotatoModeManager.ULTRA_LOW_XMX_MB} MB (LOCKED)"
            binding.tvRamWarning.text =
                "Locked to -Xmx600M -Xms256M -XX:+UseSerialGC while Ultra-Low End Mode is ON."
            binding.tvRamWarning.setTextColor(ContextCompat.getColor(context, R.color.emerald_primary))

            binding.seekResolutionScale.progress = 0
            binding.tvResolutionScaleValue.text = "50% (LOCKED)"
        } else {
            binding.seekRamAllocator.progress = ((settings.allocatedRamMb - 512) / 64).coerceIn(0, 24)
            binding.tvRamValue.text = "${settings.allocatedRamMb} MB"
            val safeMax = (deviceTotalRamMb * 0.60).toInt()
            if (settings.allocatedRamMb > safeMax) {
                binding.tvRamWarning.text =
                    "Warning: ${settings.allocatedRamMb} MB exceeds 60% of ${deviceTotalRamMb}MB device RAM and may trigger Android LMK kills."
                binding.tvRamWarning.setTextColor(ContextCompat.getColor(context, R.color.amber_snapshot))
            } else {
                binding.tvRamWarning.text =
                    "Safe for ${deviceTotalRamMb}MB physical RAM (recommended ceiling ≤ ${safeMax}MB)."
                binding.tvRamWarning.setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            }

            val resPercent = (settings.resolutionScale * 100f).toInt().coerceIn(50, 100)
            binding.seekResolutionScale.progress = ((resPercent - 50) / 5).coerceIn(0, 10)
            binding.tvResolutionScaleValue.text = "${resPercent}%"
        }
    }
}
