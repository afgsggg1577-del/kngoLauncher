package com.example.ui

import android.content.Context
import android.view.View
import android.widget.CompoundButton
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.example.ErrorCode
import com.example.ErrorDialogManager
import com.example.R
import com.example.data.model.ExecutionBackend
import com.example.data.model.LauncherSettings
import com.example.data.prefs.LauncherPreferences
import com.example.databinding.BottomSheetSettingsBinding
import com.example.engine.PotatoModeManager
import com.example.engine.VirtualWinEnvManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Manages the Ultra-Low End Mode (1GB RAM) toggle lifecycle, Execution Environment
 * (`Native Android Runtime` vs `Virtual Windows Env (Mojo Style)`) persistence,
 * real-time Virtual Env preparation UI, and automatic slider lock/restoration in Settings.
 */
object SettingsManager {

    private const val COLOR_TEXT_PRIMARY = 0xFFF1F3F5.toInt()
    private const val COLOR_TEXT_SECONDARY = 0xFF9BA1A6.toInt()
    private const val COLOR_EMERALD = 0xFF1BD96A.toInt()

    fun getExecutionBackend(context: Context): ExecutionBackend =
        LauncherPreferences(context).getSettings().executionBackend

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

    fun bindExecutionEnvironmentSection(
        context: Context,
        binding: BottomSheetSettingsBinding,
        viewModel: LauncherViewModel,
        scope: CoroutineScope,
        onImportVirtualEnvClick: (() -> Unit)? = null
    ) {
        val envManager = VirtualWinEnvManager(context.applicationContext)
        val currentBackend = viewModel.settings.value.executionBackend

        binding.rgExecutionBackend.setOnCheckedChangeListener(null)
        when (currentBackend) {
            ExecutionBackend.NATIVE_ANDROID -> binding.rbBackendNative.isChecked = true
            ExecutionBackend.VIRTUAL_WINDOWS_MOJO -> binding.rbBackendVirtualWin.isChecked = true
        }
        refreshExecutionBackendUi(context, binding, currentBackend, envManager)

        binding.rgExecutionBackend.setOnCheckedChangeListener { _, checkedId ->
            val selected = when (checkedId) {
                R.id.rbBackendVirtualWin -> ExecutionBackend.VIRTUAL_WINDOWS_MOJO
                else -> ExecutionBackend.NATIVE_ANDROID
            }
            viewModel.updateSettings { it.copy(executionBackend = selected) }
            refreshExecutionBackendUi(context, binding, selected, envManager)
        }

        binding.btnPrepareVirtualEnv.setOnClickListener {
            binding.btnPrepareVirtualEnv.isEnabled = false
            binding.btnImportVirtualEnv.isEnabled = false
            binding.progressVirtualEnv.visibility = View.VISIBLE
            binding.progressVirtualEnv.isIndeterminate = true
            binding.tvVirtualEnvProgress.visibility = View.VISIBLE
            binding.tvVirtualEnvProgress.setTextColor(COLOR_EMERALD)
            binding.tvVirtualEnvProgress.text = "Initializing Virtual Windows Env..."

            scope.launch {
                val result = envManager.ensureEnvironmentInstalled { progress ->
                    binding.root.post {
                        if (progress.isDownloading) {
                            binding.progressVirtualEnv.visibility = View.VISIBLE
                            binding.tvVirtualEnvProgress.visibility = View.VISIBLE
                            if (progress.totalBytes > 0L) {
                                binding.progressVirtualEnv.isIndeterminate = false
                                binding.progressVirtualEnv.progress = progress.percent
                                binding.tvVirtualEnvProgress.text =
                                    "${progress.statusMessage} (${progress.percent}%)"
                            } else {
                                binding.progressVirtualEnv.isIndeterminate = true
                                binding.tvVirtualEnvProgress.text = progress.statusMessage
                            }
                        }
                    }
                }

                binding.btnPrepareVirtualEnv.isEnabled = true
                binding.btnImportVirtualEnv.isEnabled = true
                result.onSuccess { status ->
                    binding.progressVirtualEnv.isIndeterminate = false
                    binding.progressVirtualEnv.progress = 100
                    binding.tvVirtualEnvProgress.text = status.summaryLabel
                    refreshExecutionBackendUi(
                        context,
                        binding,
                        viewModel.settings.value.executionBackend,
                        envManager
                    )
                    Toast.makeText(
                        context,
                        "Virtual Windows Env ready (${status.abiFolder})",
                        Toast.LENGTH_SHORT
                    ).show()
                }.onFailure { err ->
                    binding.progressVirtualEnv.visibility = View.GONE
                    binding.tvVirtualEnvProgress.setTextColor(
                        ContextCompat.getColor(context, R.color.red_danger)
                    )
                    binding.tvVirtualEnvProgress.text =
                        "[ERR-601] ${err.message?.lineSequence()?.firstOrNull().orEmpty()}"
                    refreshExecutionBackendUi(
                        context,
                        binding,
                        viewModel.settings.value.executionBackend,
                        envManager
                    )
                    ErrorDialogManager.showError(
                        context = context,
                        errorCode = ErrorCode.ERR_601,
                        title = ErrorCode.ERR_601.defaultTitle,
                        throwableOrMessage = err,
                        neutralButtonLabel = context.getString(R.string.btn_import_virtual_env),
                        onNeutralClick = {
                            onImportVirtualEnvClick?.invoke()
                        }
                    )
                }
            }
        }

        binding.btnImportVirtualEnv.setOnClickListener {
            onImportVirtualEnvClick?.invoke()
        }
    }

    fun refreshExecutionBackendUi(
        context: Context,
        binding: BottomSheetSettingsBinding,
        backend: ExecutionBackend,
        envManager: VirtualWinEnvManager = VirtualWinEnvManager(context.applicationContext)
    ) {
        binding.tvExecutionBackendDesc.text = backend.shortDescription
        val status = envManager.inspectStatus()

        if (backend == ExecutionBackend.VIRTUAL_WINDOWS_MOJO) {
            binding.tvVirtualEnvBadge.text = if (status.isReady) "MOJO WINE" else "SETUP NEEDED"
            binding.tvVirtualEnvBadge.setBackgroundResource(
                if (status.isReady) R.drawable.bg_pill_emerald else R.drawable.bg_pill_neutral
            )
            binding.tvVirtualEnvBadge.setTextColor(
                ContextCompat.getColor(
                    context,
                    if (status.isReady) R.color.emerald_primary else R.color.amber_snapshot
                )
            )
        } else {
            binding.tvVirtualEnvBadge.text = "NATIVE"
            binding.tvVirtualEnvBadge.setBackgroundResource(R.drawable.bg_pill_neutral)
            binding.tvVirtualEnvBadge.setTextColor(
                ContextCompat.getColor(context, R.color.text_secondary)
            )
        }

        binding.tvVirtualEnvStatus.text = "Virtual Win Env: ${status.summaryLabel}"
        binding.tvVirtualEnvStatus.setTextColor(
            ContextCompat.getColor(
                context,
                when {
                    !status.isSupportedAbi -> R.color.red_danger
                    status.isReady -> R.color.emerald_primary
                    else -> R.color.text_secondary
                }
            )
        )
        binding.btnPrepareVirtualEnv.text = if (status.isReady) {
            "Verify Virtual Env"
        } else {
            context.getString(R.string.btn_prepare_virtual_env)
        }
    }
}
