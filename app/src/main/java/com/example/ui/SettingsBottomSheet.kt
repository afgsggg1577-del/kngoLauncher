package com.example.ui

import android.content.Context
import android.os.Build
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.widget.SeekBar
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.example.BuildConfig
import com.example.R
import com.example.data.model.GcPreset
import com.example.data.model.JvmRuntime
import com.example.data.model.RendererBackend
import com.example.data.prefs.TouchControlPrefs
import com.example.databinding.BottomSheetSettingsBinding
import com.example.engine.JavaRuntimeManager
import com.example.engine.LaunchArgumentBuilder
import com.example.ui.game.ControlPresetManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.launch

/**
 * Lightweight XML BottomSheetDialog backed by `bottom_sheet_settings.xml`.
 * Keeps `activity_main.xml` flat and fast by only inflating runtime/HUD sliders when opened.
 */
object SettingsBottomSheet {

    fun show(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        viewModel: LauncherViewModel,
        onManualJavaInstallClick: (() -> Unit)? = null,
        onImportVirtualWinArchiveClick: (() -> Unit)? = null,
        onInstallModloaderClick: (() -> Unit)? = null,
        onManageModsClick: (() -> Unit)? = null
    ) {
        val dialog = BottomSheetDialog(context)
        val binding = BottomSheetSettingsBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(binding.root)

        val current = viewModel.settings.value
        val totalDeviceMb = viewModel.getDeviceTotalRamMb()
        val runtimeManager = JavaRuntimeManager(context)
        val touchPrefs = TouchControlPrefs(context)

        binding.btnCloseSettingsDialog.setOnClickListener { dialog.dismiss() }

        // 0. Ultra-Low End Mode (1GB RAM) Toggle & Bilingual Warning Dialog
        SettingsManager.bindUltraLowEndSection(context, binding, viewModel)

        // 0b. Execution Environment (Native Android vs Virtual Windows Env Mojo Style)
        SettingsManager.bindExecutionEnvironmentSection(
            context = context,
            binding = binding,
            viewModel = viewModel,
            scope = lifecycleOwner.lifecycleScope,
            onImportVirtualEnvClick = {
                dialog.dismiss()
                onImportVirtualWinArchiveClick?.invoke()
            }
        )

        // 1. RAM Allocator (512..2048 MB in 64MB increments -> 0..24)
        binding.seekRamAllocator.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (viewModel.settings.value.isUltraLowEndModeEnabled) return
                val ramMb = 512 + (progress * 64)
                updateRamLabels(context, binding, ramMb, totalDeviceMb)
                if (fromUser) {
                    viewModel.updateSettings { it.copy(allocatedRamMb = ramMb) }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        // 2. Resolution Scale (50%..100% in 5% steps -> 0..10)
        binding.seekResolutionScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (viewModel.settings.value.isUltraLowEndModeEnabled) return
                val pct = 50 + (progress * 5)
                binding.tvResolutionScaleValue.text = "${pct}%"
                if (fromUser) {
                    viewModel.updateSettings { it.copy(resolutionScale = pct / 100f) }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        // 3. Java Runtime Selector (Auto vs Explicit Override)
        when (current.javaRuntimeOverride) {
            null -> binding.rbJavaAuto.isChecked = true
            JvmRuntime.JAVA_8 -> binding.rbJava8.isChecked = true
            JvmRuntime.JAVA_17 -> binding.rbJava17.isChecked = true
            JvmRuntime.JAVA_21 -> binding.rbJava21.isChecked = true
        }
        binding.rgJavaOverride.setOnCheckedChangeListener { _, checkedId ->
            val overrideRuntime = when (checkedId) {
                R.id.rbJava8 -> JvmRuntime.JAVA_8
                R.id.rbJava17 -> JvmRuntime.JAVA_17
                R.id.rbJava21 -> JvmRuntime.JAVA_21
                else -> null
            }
            viewModel.updateSettings { it.copy(javaRuntimeOverride = overrideRuntime) }
        }

        // 3b. Manual Java Installation Card
        val detectedAbi = runtimeManager.detectDeviceArch()
        val installedRuntimes = JvmRuntime.entries
            .filter { runtimeManager.isRuntimeInstalled(it) }
            .joinToString(", ") { "JRE ${it.majorVersion}" }
        binding.tvManualJavaSubtitle.text = if (installedRuntimes.isNotBlank()) {
            "Detected ABI: $detectedAbi • Installed: $installedRuntimes"
        } else {
            "Detected ABI: $detectedAbi"
        }
        binding.cardManualJavaInstall.setOnClickListener {
            dialog.dismiss()
            onManualJavaInstallClick?.invoke()
        }

        // 3c & 3d. Modloader Installer & Mod Manager Cards
        binding.cardInstallModloader.setOnClickListener {
            dialog.dismiss()
            onInstallModloaderClick?.invoke()
        }
        val activeMods = ModManagerDialog.countActiveMods(context)
        binding.tvSettingsModsSubtitle.text = "$activeMods active mods in .minecraft/mods/"
        binding.cardManageMods.setOnClickListener {
            dialog.dismiss()
            onManageModsClick?.invoke()
        }

        // 4. Garbage Collector Strategy
        when (current.gcPreset) {
            GcPreset.LOW_RAM_G1GC -> binding.rbGcG1.isChecked = true
            GcPreset.SHENANDOAH_LOW_LATENCY -> binding.rbGcShenandoah.isChecked = true
            GcPreset.SERIAL_ULTRA_LOW -> binding.rbGcSerial.isChecked = true
        }
        binding.rgGcPreset.setOnCheckedChangeListener { _, checkedId ->
            val preset = when (checkedId) {
                R.id.rbGcShenandoah -> GcPreset.SHENANDOAH_LOW_LATENCY
                R.id.rbGcSerial -> GcPreset.SERIAL_ULTRA_LOW
                else -> GcPreset.LOW_RAM_G1GC
            }
            viewModel.updateSettings { it.copy(gcPreset = preset) }
        }

        // 5. Renderer Backend
        when (current.renderer) {
            RendererBackend.GL4ES -> binding.rbRendererGl4es.isChecked = true
            RendererBackend.ANGLE -> binding.rbRendererAngle.isChecked = true
            RendererBackend.ZINK -> binding.rbRendererZink.isChecked = true
        }
        binding.rgRenderer.setOnCheckedChangeListener { _, checkedId ->
            val renderer = when (checkedId) {
                R.id.rbRendererAngle -> RendererBackend.ANGLE
                R.id.rbRendererZink -> RendererBackend.ZINK
                else -> RendererBackend.GL4ES
            }
            viewModel.updateSettings { it.copy(renderer = renderer) }
        }

        // 6. Memory Reclaim, Touch Control Preset & HUD Sliders
        binding.switchKillLauncher.isChecked = current.killLauncherOnLaunch
        binding.switchKillLauncher.setOnCheckedChangeListener { _, checked ->
            viewModel.updateSettings { it.copy(killLauncherOnLaunch = checked) }
        }

        binding.tvActivePresetValue.text = ControlPresetManager.getActivePresetLabel(context)
        binding.cardTouchPreset.setOnClickListener {
            ControlPresetManager.showPresetSelectorDialog(context) { preset ->
                binding.tvActivePresetValue.text = ControlPresetManager.getActivePresetLabel(context)
                viewModel.updateSettings {
                    it.copy(
                        controlOpacity = preset.defaultOpacity,
                        controlScale = preset.defaultScale
                    )
                }
                binding.tvOpacityLabel.text = "Touch HUD Opacity: ${(preset.defaultOpacity * 100).toInt()}%"
                binding.seekTouchOpacity.progress =
                    ((preset.defaultOpacity - 0.25f) * 100f).toInt().coerceIn(0, 75)
                binding.tvScaleLabel.text = "Touch HUD Scale: ${(preset.defaultScale * 100).toInt()}%"
                binding.seekTouchScale.progress =
                    ((preset.defaultScale - 0.75f) * 100f).toInt().coerceIn(0, 65)
            }
        }

        binding.tvOpacityLabel.text = "Touch HUD Opacity: ${(current.controlOpacity * 100).toInt()}%"
        binding.seekTouchOpacity.progress = ((current.controlOpacity - 0.25f) * 100f).toInt().coerceIn(0, 75)
        binding.seekTouchOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val opacity = (25 + progress) / 100f
                binding.tvOpacityLabel.text = "Touch HUD Opacity: ${(opacity * 100).toInt()}%"
                if (fromUser) {
                    touchPrefs.saveOpacity(opacity)
                    viewModel.updateSettings { it.copy(controlOpacity = opacity) }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.tvScaleLabel.text = "Touch HUD Scale: ${(current.controlScale * 100).toInt()}%"
        binding.seekTouchScale.progress = ((current.controlScale - 0.75f) * 100f).toInt().coerceIn(0, 65)
        binding.seekTouchScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val scale = (75 + progress) / 100f
                binding.tvScaleLabel.text = "Touch HUD Scale: ${(scale * 100).toInt()}%"
                if (fromUser) {
                    touchPrefs.saveScale(scale)
                    viewModel.updateSettings { it.copy(controlScale = scale) }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        // 7. Extra JVM Args + Live Command Preview
        binding.etCustomJvmArgs.setText(current.customJvmArgs)
        binding.etCustomJvmArgs.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                viewModel.updateSettings { it.copy(customJvmArgs = s?.toString().orEmpty()) }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        // 8. About Diagnostics
        binding.tvAboutTitle.text = "About kngoLauncher v${BuildConfig.VERSION_NAME}"
        val archMode = if (runtimeManager.is32BitDevice()) {
            "32-bit (MC ≤ 1.16.5 / JRE 8)"
        } else {
            "64-bit (JRE 8 / 17 / 21)"
        }
        binding.tvAboutDeviceCompat.text =
            "Build: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\n" +
            "CPU ABI: ${runtimeManager.detectDeviceArch()} • $archMode\n" +
            "All ABIs: ${runtimeManager.detectAllSupportedAbis().joinToString().ifBlank { "unknown" }}\n" +
            "OS: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • largeHeap=true"

        val job = lifecycleOwner.lifecycleScope.launch {
            viewModel.settings.collect { settings ->
                val runtime = viewModel.resolveRuntimeForSelection()
                val is32Bit = runtimeManager.is32BitDevice()
                val baseFlags = LaunchArgumentBuilder.formatArgsPreview(settings, runtime, is32Bit)
                binding.tvJvmArgsPreview.text =
                    if (settings.executionBackend == com.example.data.model.ExecutionBackend.VIRTUAL_WINDOWS_MOJO) {
                        "[WINEPREFIX=virtual_win_env/prefix BOX64_DYNAREC=1] wine javaw.exe $baseFlags"
                    } else {
                        baseFlags
                    }
            }
        }

        dialog.setOnDismissListener { job.cancel() }
        dialog.show()
    }

    private fun updateRamLabels(
        context: Context,
        binding: BottomSheetSettingsBinding,
        allocatedMb: Int,
        deviceRamMb: Int
    ) {
        binding.tvRamValue.text = "$allocatedMb MB"
        val safeMax = (deviceRamMb * 0.60).toInt()
        if (allocatedMb > safeMax) {
            binding.tvRamWarning.text =
                "Warning: $allocatedMb MB exceeds 60% of ${deviceRamMb}MB device RAM and may trigger Android LMK kills."
            binding.tvRamWarning.setTextColor(ContextCompat.getColor(context, R.color.amber_snapshot))
        } else {
            binding.tvRamWarning.text =
                "Safe for ${deviceRamMb}MB physical RAM (recommended ceiling ≤ ${safeMax}MB)."
            binding.tvRamWarning.setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
        }
    }
}
