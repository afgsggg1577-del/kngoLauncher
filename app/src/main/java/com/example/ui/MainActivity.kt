package com.example.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.BuildConfig
import com.example.ErrorCode
import com.example.ErrorDialogManager
import com.example.R
import com.example.data.model.AccountModel
import com.example.data.model.GcPreset
import com.example.data.model.JvmRuntime
import com.example.data.model.RendererBackend
import com.example.data.model.VersionCategory
import com.example.data.model.VersionDetail
import com.example.databinding.ActivityMainBinding
import com.example.engine.JavaRuntimeManager
import com.example.engine.JvmBridge
import com.example.engine.LaunchArgumentBuilder
import com.example.engine.RuntimePreFlightResult
import com.example.ui.game.GameActivity
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: LauncherViewModel by viewModels()
    private lateinit var versionAdapter: VersionAdapter
    private var lastShownManifestError: String? = null
    private var lastShownAuthError: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        setupVersionList()
        setupCategoryFilters()
        setupSettingsPanel()
        setupAccountPanel()
        setupBottomTabs()
        observeState()
        ErrorDialogManager.showPendingCrashIfAny(this)
    }

    override fun onResume() {
        super.onResume()
        ErrorDialogManager.showPendingCrashIfAny(this)
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topHeader.setPadding(
                binding.topHeader.paddingLeft,
                sysBars.top + 12,
                binding.topHeader.paddingRight,
                binding.topHeader.paddingBottom
            )
            binding.bottomTabBar.setPadding(
                0,
                6,
                0,
                sysBars.bottom + 6
            )
            insets
        }
    }

    private fun setupVersionList() {
        versionAdapter = VersionAdapter(
            isInstalledCheck = { versionId -> viewModel.repository.isVersionInstalled(versionId) },
            onClick = { entry -> viewModel.selectVersion(entry) }
        )
        binding.recyclerVersions.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = versionAdapter
            setHasFixedSize(true)
        }

        binding.etSearchVersions.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                viewModel.setSearchQuery(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.btnRefreshManifest.setOnClickListener {
            viewModel.loadManifest(forceRefresh = true)
        }
        binding.btnRetryManifest.setOnClickListener {
            viewModel.loadManifest(forceRefresh = true)
        }

        binding.btnLaunchGame.setOnClickListener {
            viewModel.downloadAndLaunch(
                onAuthError = { code, msg, err ->
                    ErrorDialogManager.showError(
                        context = this,
                        errorCode = code,
                        title = code.defaultTitle,
                        throwableOrMessage = err ?: msg
                    )
                },
                onInstallError = { code, msg, err ->
                    ErrorDialogManager.showError(
                        context = this,
                        errorCode = code,
                        title = code.defaultTitle,
                        throwableOrMessage = err ?: msg
                    )
                },
                onReadyToLaunch = { detail, runtime, account, runtimeFetchError, runtimeErrorCode ->
                    launchIsolatedGameProcess(
                        detail = detail,
                        runtime = runtime,
                        account = account,
                        runtimeFetchError = runtimeFetchError,
                        runtimeErrorCode = runtimeErrorCode
                    )
                }
            )
        }

        binding.btnCancelDownload.setOnClickListener {
            viewModel.cancelDownload()
            binding.layoutDownloadProgress.visibility = View.GONE
            binding.btnLaunchGame.isEnabled = true
        }
    }

    private fun setupCategoryFilters() {
        binding.btnFilterAll.setOnClickListener { viewModel.setCategory(VersionCategory.ALL) }
        binding.btnFilterRelease.setOnClickListener { viewModel.setCategory(VersionCategory.RELEASE) }
        binding.btnFilterSnapshot.setOnClickListener { viewModel.setCategory(VersionCategory.SNAPSHOT) }
        binding.btnFilterBeta.setOnClickListener { viewModel.setCategory(VersionCategory.OLD_BETA) }
        binding.btnFilterAlpha.setOnClickListener { viewModel.setCategory(VersionCategory.OLD_ALPHA) }
    }

    private fun setupSettingsPanel() {
        val current = viewModel.settings.value
        val totalDeviceMb = viewModel.getDeviceTotalRamMb()

        // 512MB to 2048MB in 64MB steps -> 0..24
        binding.seekRamAllocator.progress = ((current.allocatedRamMb - 512) / 64).coerceIn(0, 24)
        updateRamLabels(current.allocatedRamMb, totalDeviceMb)

        binding.seekRamAllocator.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val ramMb = 512 + (progress * 64)
                updateRamLabels(ramMb, totalDeviceMb)
                if (fromUser) {
                    viewModel.updateSettings { it.copy(allocatedRamMb = ramMb) }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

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

        binding.switchKillLauncher.isChecked = current.killLauncherOnLaunch
        binding.switchKillLauncher.setOnCheckedChangeListener { _, checked ->
            viewModel.updateSettings { it.copy(killLauncherOnLaunch = checked) }
        }

        binding.seekTouchOpacity.progress = ((current.controlOpacity - 0.25f) * 100f).toInt().coerceIn(0, 75)
        binding.seekTouchOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val opacity = (25 + progress) / 100f
                binding.tvOpacityLabel.text = "Touch Control Opacity: ${(opacity * 100).toInt()}%"
                if (fromUser) viewModel.updateSettings { it.copy(controlOpacity = opacity) }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekTouchScale.progress = ((current.controlScale - 0.75f) * 100f).toInt().coerceIn(0, 65)
        binding.seekTouchScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val scale = (75 + progress) / 100f
                binding.tvScaleLabel.text = "Touch Button Scale: ${(scale * 100).toInt()}%"
                if (fromUser) viewModel.updateSettings { it.copy(controlScale = scale) }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.etCustomJvmArgs.setText(current.customJvmArgs)
        binding.etCustomJvmArgs.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                viewModel.updateSettings { it.copy(customJvmArgs = s?.toString().orEmpty()) }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        val runtimeManager = JavaRuntimeManager(this)
        val versionBadge = "v${BuildConfig.VERSION_NAME}"
        binding.tvAppVersionBadge.text = versionBadge
        binding.tvAboutTitle.text = "About LiteCraft $versionBadge"
        val archMode = if (runtimeManager.is32BitDevice()) "32-bit (use MC <= 1.16.5 / Java 8)" else "64-bit (Java 8 / 17 / 21)"
        binding.tvAboutDeviceCompat.text =
            "Version: ${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\n" +
            "CPU ABI: ${runtimeManager.detectDeviceArch()} • $archMode\n" +
            "Supported ABIs: ${runtimeManager.detectAllSupportedAbis().joinToString().ifBlank { "unknown" }}\n" +
            "Android OS: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • largeHeap=true"
    }

    private fun updateRamLabels(allocatedMb: Int, deviceRamMb: Int) {
        binding.tvRamValue.text = "$allocatedMb MB"
        val safeMax = (deviceRamMb * 0.60).toInt()
        if (allocatedMb > safeMax) {
            binding.tvRamWarning.text =
                "Warning: $allocatedMb MB exceeds 60% of ${deviceRamMb}MB device RAM and may trigger Android LMK kills."
            binding.tvRamWarning.setTextColor(ContextCompat.getColor(this, R.color.amber_snapshot))
        } else {
            binding.tvRamWarning.text =
                "Safe for ${deviceRamMb}MB physical RAM (recommended ceiling ≤ ${safeMax}MB)."
            binding.tvRamWarning.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
    }

    private fun setupAccountPanel() {
        binding.chipActiveAccount.setOnClickListener {
            AccountsBottomSheet.show(this, this, viewModel)
        }

        binding.btnSaveOfflineProfile.setOnClickListener {
            val username = binding.etOfflineUsername.text?.toString().orEmpty()
            viewModel.activateOfflineProfile(username)
                .onSuccess {
                    Toast.makeText(this, "Offline profile '${it.username}' active", Toast.LENGTH_SHORT).show()
                }
                .onFailure { err ->
                    ErrorDialogManager.showError(
                        context = this,
                        errorCode = ErrorCode.ERR_301,
                        title = "Offline Profile Error",
                        throwableOrMessage = err
                    )
                }
        }

        binding.btnStartMicrosoftAuth.setOnClickListener {
            viewModel.startMicrosoftDeviceCodeLogin()
        }
    }

    private fun setupBottomTabs() {
        binding.tabVersions.setOnClickListener { selectTab(0) }
        binding.tabSettings.setOnClickListener { selectTab(1) }
        binding.tabAccount.setOnClickListener { selectTab(2) }
        selectTab(0)
    }

    private fun selectTab(index: Int) {
        binding.panelVersions.visibility = if (index == 0) View.VISIBLE else View.GONE
        binding.panelSettings.visibility = if (index == 1) View.VISIBLE else View.GONE
        binding.panelAccount.visibility = if (index == 2) View.VISIBLE else View.GONE

        val active = ContextCompat.getColor(this, R.color.emerald_primary)
        val inactive = ContextCompat.getColor(this, R.color.text_secondary)

        binding.ivTabVersions.setColorFilter(if (index == 0) active else inactive)
        binding.tvTabVersions.setTextColor(if (index == 0) active else inactive)
        binding.ivTabSettings.setColorFilter(if (index == 1) active else inactive)
        binding.tvTabSettings.setTextColor(if (index == 1) active else inactive)
        binding.ivTabAccount.setColorFilter(if (index == 2) active else inactive)
        binding.tvTabAccount.setTextColor(if (index == 2) active else inactive)
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.manifestState.collect { state ->
                        when (state) {
                            is ManifestUiState.Loading -> {
                                lastShownManifestError = null
                                binding.progressManifest.visibility = View.VISIBLE
                                binding.layoutManifestError.visibility = View.GONE
                            }

                            is ManifestUiState.Success -> {
                                lastShownManifestError = null
                                binding.progressManifest.visibility = View.GONE
                                binding.layoutManifestError.visibility = View.GONE
                                versionAdapter.submitList(state.filteredVersions)
                                val launcherMb = viewModel.getCurrentLauncherMemoryMb()
                                val totalMb = viewModel.getDeviceTotalRamMb()
                                binding.tvLauncherMemory.text =
                                    "Launcher RAM: ${launcherMb}MB / ${totalMb}MB phone • ${state.allVersions.size} versions"
                            }

                            is ManifestUiState.Error -> {
                                binding.progressManifest.visibility = View.GONE
                                binding.layoutManifestError.visibility = View.VISIBLE
                                binding.tvManifestError.text = "[${state.errorCode.code}] ${state.message}"
                                val key = "${state.errorCode.code}:${state.message}"
                                if (lastShownManifestError != key) {
                                    lastShownManifestError = key
                                    ErrorDialogManager.showError(
                                        context = this@MainActivity,
                                        errorCode = state.errorCode,
                                        title = state.errorCode.defaultTitle,
                                        throwableOrMessage = state.throwable ?: state.message
                                    )
                                }
                            }
                        }
                    }
                }

                launch {
                    viewModel.selectedCategory.collect { category ->
                        updateCategoryButtonStyles(category)
                    }
                }

                launch {
                    viewModel.selectedVersion.collect { entry ->
                        versionAdapter.setSelectedVersionId(entry?.id)
                        updateHeroCard()
                    }
                }

                launch {
                    viewModel.selectedDetail.collect {
                        updateHeroCard()
                    }
                }

                launch {
                    viewModel.settings.collect { settings ->
                        updateHeroCard()
                        val runtime = viewModel.resolveRuntimeForSelection()
                        val is32Bit = JavaRuntimeManager(this@MainActivity).is32BitDevice()
                        binding.tvJvmArgsPreview.text =
                            LaunchArgumentBuilder.formatArgsPreview(settings, runtime, is32Bit)
                    }
                }

                launch {
                    viewModel.downloadProgress.collect { progress ->
                        if (progress.isDownloading) {
                            binding.layoutDownloadProgress.visibility = View.VISIBLE
                            binding.btnLaunchGame.isEnabled = false
                            binding.progressDownload.progress = progress.percent
                            binding.tvDownloadStatus.text = progress.statusMessage
                            binding.tvDownloadPercent.text = "${progress.percent}%"
                            val speedKb = progress.speedBytesPerSec / 1024L
                            binding.tvDownloadFileDetails.text =
                                "${progress.completedFiles}/${progress.totalFiles} • ${progress.currentFileName} (${speedKb} KB/s)"
                        } else {
                            binding.btnLaunchGame.isEnabled = true
                            if (progress.statusMessage.isNotBlank()) {
                                binding.layoutDownloadProgress.visibility = View.VISIBLE
                                binding.progressDownload.progress = if (progress.statusMessage.startsWith("Download failed")) 0 else 100
                                binding.tvDownloadStatus.text = progress.statusMessage
                                binding.tvDownloadPercent.text = ""
                                binding.tvDownloadFileDetails.text = ""
                            }
                        }
                    }
                }

                launch {
                    viewModel.account.collect { acc ->
                        binding.chipActiveAccount.text =
                            if (acc.isMicrosoft) "MSA: ${acc.username}" else "Offline: ${acc.username}"
                        binding.tvAccountTypeBadge.text =
                            if (acc.isMicrosoft) "MICROSOFT VERIFIED" else "OFFLINE / LOCAL PROFILE"
                        binding.tvAccountUsername.text = acc.username
                        binding.tvAccountUuid.text = "UUID: ${acc.uuid}"
                        if (binding.etOfflineUsername.text.isNullOrBlank() && !acc.isMicrosoft) {
                            binding.etOfflineUsername.setText(acc.username)
                        }
                    }
                }

                launch {
                    viewModel.msAuthState.collect { authState ->
                        when (authState) {
                            is MsAuthUiState.Idle -> {
                                lastShownAuthError = null
                                binding.layoutMsDeviceCode.visibility = View.GONE
                                binding.tvMsAuthStatus.visibility = View.GONE
                            }

                            is MsAuthUiState.RequestingCode -> {
                                lastShownAuthError = null
                                binding.tvMsAuthStatus.visibility = View.VISIBLE
                                binding.tvMsAuthStatus.text = "Requesting Microsoft device code…"
                            }

                            is MsAuthUiState.WaitingForUser -> {
                                binding.layoutMsDeviceCode.visibility = View.VISIBLE
                                binding.tvMsDeviceCode.text = authState.prompt.userCode
                                binding.tvMsCodeInstructions.text =
                                    "Enter this code at ${authState.prompt.verificationUri}, then tap Complete Sign-In."
                                binding.btnCompleteMicrosoftAuth.setOnClickListener {
                                    viewModel.completeMicrosoftDeviceCodeLogin(authState.prompt.deviceCode)
                                }
                                openBrowserForDeviceCode(authState.prompt.verificationUri)
                            }

                            is MsAuthUiState.Verifying -> {
                                binding.tvMsAuthStatus.visibility = View.VISIBLE
                                binding.tvMsAuthStatus.text = "Exchanging Xbox Live → XSTS → Minecraft token…"
                            }

                            is MsAuthUiState.Authenticated -> {
                                lastShownAuthError = null
                                binding.layoutMsDeviceCode.visibility = View.GONE
                                binding.tvMsAuthStatus.visibility = View.VISIBLE
                                binding.tvMsAuthStatus.text = "Signed in as ${authState.profile.username}"
                            }

                            is MsAuthUiState.Failed -> {
                                binding.tvMsAuthStatus.visibility = View.VISIBLE
                                binding.tvMsAuthStatus.text = "[${authState.errorCode.code}] ${authState.error}"
                                val key = "${authState.errorCode.code}:${authState.error}"
                                if (lastShownAuthError != key) {
                                    lastShownAuthError = key
                                    ErrorDialogManager.showError(
                                        context = this@MainActivity,
                                        errorCode = authState.errorCode,
                                        title = authState.errorCode.defaultTitle,
                                        throwableOrMessage = authState.throwable ?: authState.error
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun updateCategoryButtonStyles(selected: VersionCategory) {
        val activeColor = ContextCompat.getColor(this, R.color.emerald_primary)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)
        val pairs = listOf(
            binding.btnFilterAll to VersionCategory.ALL,
            binding.btnFilterRelease to VersionCategory.RELEASE,
            binding.btnFilterSnapshot to VersionCategory.SNAPSHOT,
            binding.btnFilterBeta to VersionCategory.OLD_BETA,
            binding.btnFilterAlpha to VersionCategory.OLD_ALPHA
        )
        pairs.forEach { (btn, cat) ->
            btn.setTextColor(if (cat == selected) activeColor else inactiveColor)
        }
    }

    private fun updateHeroCard() {
        val entry = viewModel.selectedVersion.value
        val settings = viewModel.settings.value
        val runtime = viewModel.resolveRuntimeForSelection()
        if (entry == null) {
            binding.tvSelectedVersionTitle.text = "Select a Minecraft version"
            binding.tvSelectedRuntimeInfo.text = "Loading Mojang manifest…"
            return
        }
        val installed = viewModel.repository.isVersionInstalled(entry.id)
        val is32BitIncompatible = JavaRuntimeManager(this).is32BitDevice() && runtime != JvmRuntime.JAVA_8
        binding.tvSelectedVersionTitle.text = "${entry.id} (${entry.category.displayLabel})"
        binding.tvSelectedRuntimeInfo.text = if (is32BitIncompatible) {
            "32-bit device: ${runtime.displayName} is 64-bit only — pick MC 1.16.5 or older (Java 8)"
        } else {
            "${runtime.displayName} • ${settings.allocatedRamMb}MB RAM • ${settings.renderer.name}"
        }
        binding.btnLaunchGame.setText(if (installed) R.string.btn_launch_ready else R.string.btn_launch)
    }

    private fun openBrowserForDeviceCode(url: String) {
        runCatching {
            CustomTabsIntent.Builder().build().launchUrl(this, Uri.parse(url))
        }.onFailure {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }
    }

    private fun launchIsolatedGameProcess(
        detail: VersionDetail,
        runtime: JvmRuntime,
        account: AccountModel,
        runtimeFetchError: String? = null,
        runtimeErrorCode: ErrorCode? = null
    ) {
        val settings = viewModel.settings.value
        val runtimeManager = JavaRuntimeManager(this)
        val preflight = runtimeManager.verifyPreLaunchEnvironment(
            runtime = runtime,
            rendererLibName = settings.renderer.libName
        )

        if (!preflight.isReady) {
            // Write diagnostic details into latestlog.txt and DO NOT kill the launcher process
            JvmBridge.resetLatestLog(this, "=== LiteCraft Pre-Launch Check Failed (${detail.id}) ===")
            if (!runtimeFetchError.isNullOrBlank()) {
                JvmBridge.appendLatestLog(this, "Auto-Fetch Error: $runtimeFetchError")
            }
            JvmBridge.appendLatestLog(this, preflight.formatReport())
            showMissingRuntimeDialog(
                detail = detail,
                runtime = runtime,
                account = account,
                preflight = preflight,
                runtimeFetchError = runtimeFetchError,
                runtimeErrorCode = runtimeErrorCode
            )
            return
        }

        startGameActivity(detail, runtime, account, killLauncher = settings.killLauncherOnLaunch)
    }

    private fun startGameActivity(
        detail: VersionDetail,
        runtime: JvmRuntime,
        account: AccountModel,
        killLauncher: Boolean
    ) {
        val settings = viewModel.settings.value
        val intent = Intent(this, GameActivity::class.java).apply {
            putExtra(GameActivity.EXTRA_VERSION_ID, detail.id)
            putExtra(GameActivity.EXTRA_VERSION_TYPE, detail.type)
            putExtra(GameActivity.EXTRA_MAIN_CLASS, detail.mainClass)
            putExtra(GameActivity.EXTRA_ASSET_INDEX_ID, detail.assetIndex?.id ?: detail.assets ?: "legacy")
            putExtra(GameActivity.EXTRA_RUNTIME_NAME, runtime.name)
            putExtra(GameActivity.EXTRA_SETTINGS, settings)
            putExtra(GameActivity.EXTRA_ACCOUNT, account)
        }
        startActivity(intent)

        // Only reclaim launcher UI memory once pre-launch runtime checks succeeded
        if (killLauncher) {
            finishAndRemoveTask()
            binding.root.postDelayed({
                Process.killProcess(Process.myPid())
            }, 350L)
        }
    }

    private fun showMissingRuntimeDialog(
        detail: VersionDetail,
        runtime: JvmRuntime,
        account: AccountModel,
        preflight: RuntimePreFlightResult,
        runtimeFetchError: String? = null,
        runtimeErrorCode: ErrorCode? = null
    ) {
        val errorCode = when {
            runtimeErrorCode != null -> runtimeErrorCode
            preflight.is32BitDevice && runtime != JvmRuntime.JAVA_8 -> ErrorCode.ERR_202
            preflight.jvmLibFile == null || preflight.javaBinFile == null || preflight.missingNativeLibs.isNotEmpty() || !runtimeFetchError.isNullOrBlank() -> ErrorCode.ERR_201
            preflight.gl4esLibFile == null -> ErrorCode.ERR_402
            !preflight.jniBridgeLoaded -> ErrorCode.ERR_401
            else -> ErrorCode.ERR_201
        }
        val report = buildString {
            if (!runtimeFetchError.isNullOrBlank()) {
                appendLine("Runtime Auto-Fetch Error:")
                appendLine(" • $runtimeFetchError")
                appendLine()
            }
            append(preflight.formatReport())
        }
        ErrorDialogManager.showError(
            context = this,
            errorCode = errorCode,
            title = "Missing Runtime / Native Libraries",
            throwableOrMessage = report,
            neutralButtonLabel = "Open HUD Preview",
            onNeutralClick = {
                // Launch GameActivity safely without killing MainActivity
                startGameActivity(detail, runtime, account, killLauncher = false)
            }
        )
    }
}
