package com.example.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.ErrorCode
import com.example.ErrorDialogManager
import com.example.LauncherApp
import com.example.R
import com.example.databinding.DialogModloaderBinding
import com.example.engine.FabricGameVersion
import com.example.engine.FabricInstaller
import com.example.engine.FabricLoaderBuild
import com.example.engine.ForgeInstaller
import com.example.engine.ForgePromotionBuild
import com.example.engine.VirtualWinEnvManager
import kotlinx.coroutines.launch

/**
 * Lightweight flat dark modal dialog for installing Fabric and Forge modloader profiles.
 */
object ModloaderInstallerDialog {

    private const val MODE_FABRIC = 0
    private const val MODE_FORGE = 1

    fun show(
        activity: AppCompatActivity,
        initialGameVersion: String? = null,
        onPickLocalForgeJar: () -> Unit,
        onModloaderInstalled: (profileId: String) -> Unit
    ) {
        val binding = DialogModloaderBinding.inflate(LayoutInflater.from(activity))
        val dialog = AlertDialog.Builder(activity)
            .setView(binding.root)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val httpClient = (activity.application as LauncherApp).okHttpClient
        var activeMode = MODE_FABRIC
        var fabricGameVersions: List<FabricGameVersion> = emptyList()
        var fabricLoaderBuilds: List<FabricLoaderBuild> = emptyList()
        var forgeBuilds: List<ForgePromotionBuild> = emptyList()
        var forgeLoaded = false

        fun updateTabStyling() {
            val emerald = ContextCompat.getColor(activity, R.color.emerald_primary)
            val emeraldTint = ContextCompat.getColor(activity, R.color.emerald_tint)
            val secondary = ContextCompat.getColor(activity, R.color.text_secondary)
            val stroke = ContextCompat.getColor(activity, R.color.bg_stroke)
            val obsidian = ContextCompat.getColor(activity, R.color.bg_obsidian)

            val isFabric = activeMode == MODE_FABRIC
            binding.layoutFabricPanel.visibility = if (isFabric) View.VISIBLE else View.GONE
            binding.layoutForgePanel.visibility = if (isFabric) View.GONE else View.VISIBLE

            binding.btnTabFabric.setTextColor(if (isFabric) emerald else secondary)
            binding.btnTabFabric.backgroundTintList = ColorStateList.valueOf(if (isFabric) emeraldTint else obsidian)
            binding.btnTabFabric.strokeColor = ColorStateList.valueOf(if (isFabric) emerald else stroke)

            binding.btnTabForge.setTextColor(if (!isFabric) emerald else secondary)
            binding.btnTabForge.backgroundTintList = ColorStateList.valueOf(if (!isFabric) emeraldTint else obsidian)
            binding.btnTabForge.strokeColor = ColorStateList.valueOf(if (!isFabric) emerald else stroke)
        }

        fun setBusy(busy: Boolean, statusText: String? = null, isError: Boolean = false) {
            binding.progressModloader.visibility = if (busy) View.VISIBLE else View.GONE
            binding.btnInstallFabric.isEnabled = !busy
            binding.btnInstallForge.isEnabled = !busy
            binding.btnPickLocalForgeJar.isEnabled = !busy
            binding.btnTabFabric.isEnabled = !busy
            binding.btnTabForge.isEnabled = !busy
            if (!statusText.isNullOrBlank()) {
                binding.tvModloaderStatus.visibility = View.VISIBLE
                binding.tvModloaderStatus.text = statusText
                binding.tvModloaderStatus.setTextColor(
                    ContextCompat.getColor(
                        activity,
                        if (isError) R.color.red_danger else R.color.emerald_primary
                    )
                )
            } else if (!busy) {
                binding.tvModloaderStatus.visibility = View.GONE
            }
        }

        fun <T> bindSpinner(
            spinner: android.widget.Spinner,
            items: List<T>,
            labelOf: (T) -> String
        ) {
            val labels = items.map(labelOf)
            val adapter = object : ArrayAdapter<String>(
                activity,
                android.R.layout.simple_spinner_item,
                labels
            ) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getView(position, convertView, parent) as TextView
                    v.setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                    v.textSize = 13f
                    return v
                }

                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getDropDownView(position, convertView, parent) as TextView
                    v.setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                    v.setBackgroundColor(ContextCompat.getColor(activity, R.color.bg_surface))
                    v.setPadding(28, 22, 28, 22)
                    v.textSize = 13f
                    return v
                }
            }
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinner.adapter = adapter
        }

        fun loadFabricLoadersFor(gameVer: String) {
            activity.lifecycleScope.launch {
                setBusy(true, "Fetching Fabric Loader builds for $gameVer...")
                FabricInstaller.fetchLoaderBuilds(gameVer)
                    .onSuccess { builds ->
                        fabricLoaderBuilds = builds
                        bindSpinner(binding.spinnerFabricLoaderBuild, builds) { build ->
                            val tag = if (build.stable) "Stable" else "Beta"
                            "${build.loaderVersion} ($tag)"
                        }
                        setBusy(false, "Ready: Fabric for Minecraft $gameVer")
                    }
                    .onFailure { err ->
                        setBusy(false, "[ERR-501] ${err.message}", isError = true)
                    }
            }
        }

        fun loadFabricGameVersions() {
            activity.lifecycleScope.launch {
                setBusy(true, "Fetching supported Fabric game versions...")
                FabricInstaller.fetchSupportedGameVersions(stableOnly = true)
                    .onSuccess { versions ->
                        fabricGameVersions = versions
                        bindSpinner(binding.spinnerFabricGameVersion, versions) { it.version }
                        val preferredIdx = initialGameVersion
                            ?.let { target -> versions.indexOfFirst { it.version == target } }
                            ?.takeIf { it >= 0 }
                            ?: 0
                        binding.spinnerFabricGameVersion.setSelection(preferredIdx, false)
                        versions.getOrNull(preferredIdx)?.let { loadFabricLoadersFor(it.version) }
                            ?: setBusy(false)
                    }
                    .onFailure { err ->
                        setBusy(false, "[ERR-501] ${err.message}", isError = true)
                        ErrorDialogManager.showError(
                            context = activity,
                            errorCode = ErrorCode.ERR_501,
                            title = ErrorCode.ERR_501.defaultTitle,
                            throwableOrMessage = err
                        )
                    }
            }
        }

        fun loadForgePromotionsIfNeeded() {
            val winReady = VirtualWinEnvManager(activity).inspectStatus().isReady
            binding.tvForgeBackendHint.text = if (winReady) {
                "Install Path: Fast Virtual Env (javaw.exe --installClient)"
            } else {
                "Install Path: Direct JSON Extraction + Maven"
            }
            if (forgeLoaded) return
            activity.lifecycleScope.launch {
                setBusy(true, "Fetching Forge builds (promotions_slim.json)...")
                ForgeInstaller.fetchPromotions()
                    .onSuccess { builds ->
                        forgeLoaded = true
                        forgeBuilds = builds
                        bindSpinner(binding.spinnerForgeBuild, builds) { it.displayLabel }
                        val preferredIdx = initialGameVersion
                            ?.let { target ->
                                builds.indexOfFirst { it.mcVersion == target && it.channel == "recommended" }
                                    .takeIf { it >= 0 }
                                    ?: builds.indexOfFirst { it.mcVersion == target }
                            }
                            ?.takeIf { it >= 0 }
                            ?: 0
                        binding.spinnerForgeBuild.setSelection(preferredIdx, false)
                        setBusy(false, "Loaded ${builds.size} Forge builds")
                    }
                    .onFailure { err ->
                        setBusy(false, "[ERR-501] ${err.message}", isError = true)
                        ErrorDialogManager.showError(
                            context = activity,
                            errorCode = ErrorCode.ERR_501,
                            title = ErrorCode.ERR_501.defaultTitle,
                            throwableOrMessage = err
                        )
                    }
            }
        }

        binding.spinnerFabricGameVersion.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            var initialized = false
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!initialized) {
                    initialized = true
                    return
                }
                fabricGameVersions.getOrNull(position)?.let { loadFabricLoadersFor(it.version) }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.btnTabFabric.setOnClickListener {
            activeMode = MODE_FABRIC
            updateTabStyling()
        }
        binding.btnTabForge.setOnClickListener {
            activeMode = MODE_FORGE
            updateTabStyling()
            loadForgePromotionsIfNeeded()
        }
        binding.btnCloseModloader.setOnClickListener { dialog.dismiss() }

        binding.btnInstallFabric.setOnClickListener {
            val gameVer = fabricGameVersions.getOrNull(binding.spinnerFabricGameVersion.selectedItemPosition)?.version
            val loaderVer = fabricLoaderBuilds.getOrNull(binding.spinnerFabricLoaderBuild.selectedItemPosition)?.loaderVersion
            if (gameVer.isNullOrBlank() || loaderVer.isNullOrBlank()) {
                Toast.makeText(activity, "Select both Minecraft and Fabric Loader versions", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            activity.lifecycleScope.launch {
                setBusy(true, "Installing Fabric $loaderVer for $gameVer...")
                FabricInstaller.installFabricProfile(
                    context = activity,
                    gameVersion = gameVer,
                    loaderVersion = loaderVer,
                    httpClient = httpClient,
                    onStatus = { status ->
                        activity.runOnUiThread { setBusy(true, status) }
                    }
                ).onSuccess { result ->
                    setBusy(false, "Installed ${result.profileId}")
                    Toast.makeText(
                        activity,
                        "Installed ${result.profileId}",
                        Toast.LENGTH_LONG
                    ).show()
                    onModloaderInstalled(result.profileId)
                    dialog.dismiss()
                }.onFailure { err ->
                    setBusy(false, "[ERR-501] ${err.message}", isError = true)
                    ErrorDialogManager.showError(
                        context = activity,
                        errorCode = ErrorCode.ERR_501,
                        title = ErrorCode.ERR_501.defaultTitle,
                        throwableOrMessage = err
                    )
                }
            }
        }

        binding.btnInstallForge.setOnClickListener {
            val selectedBuild = forgeBuilds.getOrNull(binding.spinnerForgeBuild.selectedItemPosition)
            if (selectedBuild == null) {
                Toast.makeText(activity, "Select a Forge build first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            activity.lifecycleScope.launch {
                setBusy(true, "Installing Forge ${selectedBuild.mcVersion}-${selectedBuild.forgeVersion}...")
                ForgeInstaller.installOfficialForgeBuild(
                    context = activity,
                    mcVersion = selectedBuild.mcVersion,
                    forgeVersion = selectedBuild.forgeVersion,
                    httpClient = httpClient,
                    onStatus = { status ->
                        activity.runOnUiThread { setBusy(true, status) }
                    }
                ).onSuccess { result ->
                    setBusy(false, "Installed ${result.profileId}")
                    Toast.makeText(
                        activity,
                        "Installed ${result.profileId} (${result.installPathUsed})",
                        Toast.LENGTH_LONG
                    ).show()
                    onModloaderInstalled(result.profileId)
                    dialog.dismiss()
                }.onFailure { err ->
                    setBusy(false, "[ERR-501] ${err.message}", isError = true)
                    ErrorDialogManager.showError(
                        context = activity,
                        errorCode = ErrorCode.ERR_501,
                        title = ErrorCode.ERR_501.defaultTitle,
                        throwableOrMessage = err
                    )
                }
            }
        }

        binding.btnPickLocalForgeJar.setOnClickListener {
            dialog.dismiss()
            onPickLocalForgeJar()
        }

        updateTabStyling()
        loadFabricGameVersions()
        dialog.show()
    }
}
