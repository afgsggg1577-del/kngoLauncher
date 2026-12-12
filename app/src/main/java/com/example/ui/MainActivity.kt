package com.example.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.text.Editable
import android.text.TextWatcher
import android.view.View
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
import com.example.data.model.JvmRuntime
import com.example.data.model.VersionCategory
import com.example.data.model.VersionDetail
import com.example.data.remote.UpdateChecker
import com.example.databinding.ActivityMainBinding
import com.example.engine.JavaRuntimeManager
import com.example.engine.JvmBridge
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
        setupQuickModals()
        setupCommunityLinks()
        observeState()
        checkForAppUpdates()
        ErrorDialogManager.showPendingCrashIfAny(this)
    }

    override fun onResume() {
        super.onResume()
        ErrorDialogManager.showPendingCrashIfAny(this)
    }

    private fun applyEdgeToEdgeInsets() {
        val initialTopPad = binding.topHeader.paddingTop
        val initialBottomPad = binding.bottomActionBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topHeader.setPadding(
                binding.topHeader.paddingLeft,
                initialTopPad + sysBars.top,
                binding.topHeader.paddingRight,
                binding.topHeader.paddingBottom
            )
            binding.bottomActionBar.setPadding(
                binding.bottomActionBar.paddingLeft,
                binding.bottomActionBar.paddingTop,
                binding.bottomActionBar.paddingRight,
                initialBottomPad + sysBars.bottom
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

    private fun setupQuickModals() {
        binding.chipActiveAccount.setOnClickListener {
            AccountsBottomSheet.show(this, this, viewModel)
        }
        binding.chipRamSettings.setOnClickListener {
            SettingsBottomSheet.show(this, this, viewModel)
        }
        binding.btnOpenSettings.setOnClickListener {
            SettingsBottomSheet.show(this, this, viewModel)
        }
    }

    private fun setupCommunityLinks() {
        binding.btnDiscord.setOnClickListener {
            openExternalUrlSafely(UpdateChecker.DISCORD_INVITE_URL)
        }
        binding.btnGithub.setOnClickListener {
            openExternalUrlSafely(UpdateChecker.RELEASES_FALLBACK_URL)
        }
    }

    private fun checkForAppUpdates() {
        lifecycleScope.launch {
            val update = UpdateChecker.checkForUpdate(BuildConfig.VERSION_NAME) ?: return@launch
            if (isFinishing || isDestroyed) return@launch
            binding.tvUpdateVersionText.text = "v${update.normalizedVersion} ready on GitHub"
            binding.layoutUpdateBanner.visibility = View.VISIBLE
            binding.btnDownloadUpdate.setOnClickListener {
                openExternalUrlSafely(update.htmlUrl)
            }
            binding.btnDismissUpdate.setOnClickListener {
                binding.layoutUpdateBanner.visibility = View.GONE
            }
        }
    }

    private fun openExternalUrlSafely(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No browser app installed to open link", Toast.LENGTH_SHORT).show()
        }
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
                                    "RAM ${launcherMb}MB/${totalMb}MB • ${state.allVersions.size} versions"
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
                    viewModel.settings.collect {
                        updateHeroCard()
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
                                val isErrorStatus = progress.statusMessage.contains("failed", ignoreCase = true) ||
                                    progress.statusMessage.startsWith("[ERR-")
                                binding.progressDownload.progress = if (isErrorStatus) 0 else 100
                                binding.tvDownloadStatus.text = progress.statusMessage
                                binding.tvDownloadPercent.text = ""
                                binding.tvDownloadFileDetails.text = ""
                            } else {
                                binding.layoutDownloadProgress.visibility = View.GONE
                            }
                        }
                    }
                }

                launch {
                    viewModel.account.collect { acc ->
                        binding.chipActiveAccount.text = acc.username
                    }
                }

                launch {
                    viewModel.msAuthState.collect { authState ->
                        when (authState) {
                            is MsAuthUiState.Idle,
                            is MsAuthUiState.RequestingCode,
                            is MsAuthUiState.Verifying,
                            is MsAuthUiState.Authenticated -> {
                                lastShownAuthError = null
                            }

                            is MsAuthUiState.WaitingForUser -> {
                                openBrowserForDeviceCode(authState.prompt.verificationUri)
                            }

                            is MsAuthUiState.Failed -> {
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
        val activeBg = ContextCompat.getColor(this, R.color.emerald_tint)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)
        val inactiveBg = ContextCompat.getColor(this, android.R.color.transparent)
        val inactiveStroke = ContextCompat.getColor(this, R.color.bg_stroke)

        val pairs = listOf(
            binding.btnFilterAll to VersionCategory.ALL,
            binding.btnFilterRelease to VersionCategory.RELEASE,
            binding.btnFilterSnapshot to VersionCategory.SNAPSHOT,
            binding.btnFilterBeta to VersionCategory.OLD_BETA,
            binding.btnFilterAlpha to VersionCategory.OLD_ALPHA
        )
        pairs.forEach { (btn, cat) ->
            val isSelected = cat == selected
            btn.setTextColor(if (isSelected) activeColor else inactiveColor)
            btn.backgroundTintList = ColorStateList.valueOf(if (isSelected) activeBg else inactiveBg)
            btn.strokeColor = ColorStateList.valueOf(if (isSelected) activeColor else inactiveStroke)
        }
    }

    private fun updateHeroCard() {
        val entry = viewModel.selectedVersion.value
        val settings = viewModel.settings.value
        val runtime = viewModel.resolveRuntimeForSelection()
        binding.tvSelectedRuntimeBadge.text = if (settings.javaRuntimeOverride != null) {
            "JRE ${runtime.majorVersion} (LOCKED)"
        } else {
            "JRE ${runtime.majorVersion}"
        }
        binding.chipRamSettings.text = "${settings.allocatedRamMb} MB"

        if (entry == null) {
            binding.tvSelectedVersionTitle.text = "Select a Minecraft version"
            binding.tvSelectedRuntimeInfo.text = "Loading Mojang manifest…"
            return
        }

        val installed = viewModel.repository.isVersionInstalled(entry.id)
        val is32BitIncompatible = JavaRuntimeManager(this).is32BitDevice() && runtime != JvmRuntime.JAVA_8
        val resPct = (settings.resolutionScale * 100f).toInt()
        binding.tvSelectedVersionTitle.text = "${entry.id} • ${entry.category.displayLabel}"
        binding.tvSelectedRuntimeInfo.text = if (is32BitIncompatible) {
            "32-bit ABI: ${runtime.displayName} unsupported — pick MC ≤ 1.16.5 (JRE 8)"
        } else {
            "${settings.renderer.name} • ${settings.gcPreset.name.replace('_', ' ')} • ${resPct}% Scale"
        }
        binding.btnLaunchGame.setText(if (installed) R.string.btn_launch_ready else R.string.btn_launch)
    }

    private fun openBrowserForDeviceCode(url: String) {
        try {
            CustomTabsIntent.Builder().build().launchUrl(this, Uri.parse(url))
        } catch (_: Throwable) {
            openExternalUrlSafely(url)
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
            JvmBridge.resetLatestLog(this, "=== kngoLauncher Pre-Launch Check Failed (${detail.id}) ===")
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
                startGameActivity(detail, runtime, account, killLauncher = false)
            }
        )
    }
}
