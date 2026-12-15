package com.example.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.BuildConfig
import com.example.ErrorCode
import com.example.ErrorDialogManager
import com.example.R
import com.example.data.model.AccountModel
import com.example.data.model.ExecutionBackend
import com.example.data.model.JvmRuntime
import com.example.data.model.VersionDetail
import com.example.data.prefs.LauncherPreferences
import com.example.data.remote.UpdateChecker
import com.example.databinding.ActivityMainBinding
import com.example.engine.JavaRuntimeManager
import com.example.engine.JvmBridge
import com.example.engine.ManualJavaInstaller
import com.example.engine.OfflineSkinManager
import com.example.engine.PotatoModeManager
import com.example.engine.RuntimePreFlightResult
import com.example.engine.VersionInstaller
import com.example.engine.VirtualWinEnvManager
import com.example.ui.game.GameActivity
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: LauncherViewModel by viewModels()
    private var lastShownManifestError: String? = null
    private var lastShownAuthError: String? = null
    private var latestReleaseDownloadUrl: String = UpdateChecker.RELEASES_FALLBACK_URL

    private val drawerBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (binding.drawerLayout.isDrawerOpen(GravityCompat.END)) {
                binding.drawerLayout.closeDrawer(GravityCompat.END)
            }
        }
    }

    private val manualJrePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            ManualJavaInstaller.installFromUri(this, uri) {
                updateGameInstanceCard()
            }
        }
    }

    private val offlineSkinPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val selectedVer = viewModel.selectedVersion.value?.id
                ?: viewModel.prefs.getSelectedVersionId()
            OfflineSkinManager.handlePickedSkinUri(this, uri, selectedVer) { skinPath ->
                viewModel.updateOfflineSkinMetadata(skinPath)
            }
        }
    }

    private val virtualWinEnvPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importVirtualWinArchive(uri) { result ->
                result.onSuccess { status ->
                    Toast.makeText(
                        this,
                        "Virtual Windows Env ready (${status.abiFolder})",
                        Toast.LENGTH_LONG
                    ).show()
                    updateGameInstanceCard()
                }.onFailure { err ->
                    ErrorDialogManager.showError(
                        context = this,
                        errorCode = ErrorCode.ERR_601,
                        title = ErrorCode.ERR_601.defaultTitle,
                        throwableOrMessage = err
                    )
                }
            }
        }
    }

    private val modJarPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        ModManagerDialog.importModsFromUris(this, uris)
            .onSuccess { imported ->
                Toast.makeText(
                    this,
                    "Added ${imported.size} mod(s) to .minecraft/mods/",
                    Toast.LENGTH_SHORT
                ).show()
                ModManagerDialog.notifyModsImported()
                updateGameInstanceCard()
            }
            .onFailure { err ->
                ErrorDialogManager.showError(
                    context = this,
                    errorCode = ErrorCode.ERR_501,
                    title = ErrorCode.ERR_501.defaultTitle,
                    throwableOrMessage = err
                )
            }
    }

    private val forgeInstallerPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            Toast.makeText(
                this@MainActivity,
                "Installing Forge from selected JAR...",
                Toast.LENGTH_SHORT
            ).show()
            val httpClient = (application as com.example.LauncherApp).okHttpClient
            com.example.engine.ForgeInstaller.installFromUri(
                context = this@MainActivity,
                uri = uri,
                httpClient = httpClient
            ).onSuccess { result ->
                Toast.makeText(
                    this@MainActivity,
                    "Installed ${result.profileId} (${result.installPathUsed})",
                    Toast.LENGTH_LONG
                ).show()
                viewModel.refreshLocalVersionsAndSelect(result.profileId)
                updateGameInstanceCard()
            }.onFailure { err ->
                ErrorDialogManager.showError(
                    context = this@MainActivity,
                    errorCode = ErrorCode.ERR_501,
                    title = ErrorCode.ERR_501.defaultTitle,
                    throwableOrMessage = err
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applySavedOrientation(viewModel.prefs.getMenuOrientation())
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        updateOrientationToggleUi()
        applyEdgeToEdgeInsets()
        setupHeaderAndDrawer()
        setupSupportAndOrientationControls()
        setupGameInstanceCard()
        setupLaunchAndCommunityFooter()
        observeState()

        viewModel.ensureComponentsOnFirstLaunch { code, msg, err ->
            if (!isFinishing && !isDestroyed) {
                ErrorDialogManager.showError(
                    context = this,
                    errorCode = code,
                    title = code.defaultTitle,
                    throwableOrMessage = err ?: msg,
                    neutralButtonLabel = "Manual Java Install",
                    onNeutralClick = {
                        ManualJavaInstaller.showInstallDialog(this) {
                            manualJrePickerLauncher.launch(arrayOf("*/*"))
                        }
                    }
                )
            }
        }
        ErrorDialogManager.showPendingCrashIfAny(this)
    }

    override fun onResume() {
        super.onResume()
        ErrorDialogManager.showPendingCrashIfAny(this)
    }

    private fun applyEdgeToEdgeInsets() {
        val initialRootLeft = binding.rootContainer.paddingLeft
        val initialRootRight = binding.rootContainer.paddingRight
        val initialHeaderTop = binding.topHeader.paddingTop
        val initialBottomPad = binding.bottomActionBar.paddingBottom
        val initialScrollBottomPad = binding.mainScrollContainer.paddingBottom
        val initialDrawerTop = binding.updatesDrawer.paddingTop
        val initialDrawerBottom = binding.updatesDrawer.paddingBottom
        val initialDrawerRight = binding.updatesDrawer.paddingRight

        ViewCompat.setOnApplyWindowInsetsListener(binding.drawerLayout) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.rootContainer.setPadding(
                initialRootLeft + bars.left,
                binding.rootContainer.paddingTop,
                initialRootRight + bars.right,
                binding.rootContainer.paddingBottom
            )
            binding.topHeader.setPadding(
                binding.topHeader.paddingLeft,
                initialHeaderTop + bars.top,
                binding.topHeader.paddingRight,
                binding.topHeader.paddingBottom
            )
            val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            binding.mainScrollContainer.setPadding(
                binding.mainScrollContainer.paddingLeft,
                binding.mainScrollContainer.paddingTop,
                binding.mainScrollContainer.paddingRight,
                if (isLandscape) initialScrollBottomPad + bars.bottom else initialScrollBottomPad
            )
            binding.bottomActionBar.setPadding(
                binding.bottomActionBar.paddingLeft,
                binding.bottomActionBar.paddingTop,
                binding.bottomActionBar.paddingRight,
                initialBottomPad + bars.bottom
            )
            binding.updatesDrawer.setPadding(
                binding.updatesDrawer.paddingLeft,
                initialDrawerTop + bars.top,
                initialDrawerRight + bars.right,
                initialDrawerBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupHeaderAndDrawer() {
        binding.tvAppVersionBadge.text = getString(R.string.app_version_badge)
        binding.tvDrawerInstalledLabel.text = "Installed: v${BuildConfig.VERSION_NAME}"

        binding.btnOpenSettings.setOnClickListener {
            openSettingsSheet()
        }

        onBackPressedDispatcher.addCallback(this, drawerBackCallback)
        binding.drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) {
                if (drawerView.id == R.id.updatesDrawer) {
                    drawerBackCallback.isEnabled = true
                }
            }

            override fun onDrawerClosed(drawerView: View) {
                if (drawerView.id == R.id.updatesDrawer) {
                    drawerBackCallback.isEnabled = false
                }
            }
        })

        binding.btnOpenUpdatesDrawer.setOnClickListener {
            if (binding.drawerLayout.isDrawerOpen(GravityCompat.END)) {
                binding.drawerLayout.closeDrawer(GravityCompat.END)
            } else {
                binding.drawerLayout.openDrawer(GravityCompat.END)
            }
        }

        binding.btnCloseUpdatesDrawer.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.END)
        }

        binding.btnRefreshUpdates.setOnClickListener {
            viewModel.refreshLatestReleaseInfo(BuildConfig.VERSION_NAME)
        }

        binding.btnDrawerDownloadLatest.setOnClickListener {
            openExternalUrlSafely(latestReleaseDownloadUrl)
        }
    }

    private fun setupSupportAndOrientationControls() {
        binding.cardSupportNotice.setOnClickListener {
            openExternalUrlSafely(UpdateChecker.DISCORD_INVITE_URL)
        }

        binding.btnToggleOrientation.setOnClickListener {
            val nextOrientation =
                if (viewModel.prefs.getMenuOrientation() == LauncherPreferences.ORIENTATION_LANDSCAPE) {
                    LauncherPreferences.ORIENTATION_PORTRAIT
                } else {
                    LauncherPreferences.ORIENTATION_LANDSCAPE
                }
            viewModel.prefs.setMenuOrientation(nextOrientation)
            updateOrientationToggleUi()
            applySavedOrientation(nextOrientation)
        }
    }

    private fun applySavedOrientation(orientation: String) {
        val targetOrientation = if (orientation == LauncherPreferences.ORIENTATION_LANDSCAPE) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (requestedOrientation != targetOrientation) {
            requestedOrientation = targetOrientation
        }
    }

    private fun updateOrientationToggleUi() {
        val isLandscape =
            viewModel.prefs.getMenuOrientation() == LauncherPreferences.ORIENTATION_LANDSCAPE
        binding.tvOrientationLabel.setText(
            if (isLandscape) R.string.orientation_portrait_label
            else R.string.orientation_landscape_label
        )
        binding.ivOrientationIcon.contentDescription = getString(
            if (isLandscape) R.string.orientation_portrait_label
            else R.string.orientation_landscape_label
        )
    }

    private fun setupGameInstanceCard() {
        binding.rowVersionSelector.setOnClickListener {
            VersionPickerBottomSheet.show(
                context = this,
                lifecycleOwner = this,
                viewModel = viewModel,
                onInstallModloaderClick = { openModloaderInstallerDialog() }
            )
        }
        binding.btnChangeAccount.setOnClickListener {
            AccountsBottomSheet.show(this, this, viewModel) {
                openOfflineSkinDialog()
            }
        }
        binding.chipRamStatus.setOnClickListener {
            openSettingsSheet()
        }
        binding.chipPotatoStatus.setOnClickListener {
            openSettingsSheet()
        }
        binding.btnManageMods.setOnClickListener {
            openModManagerDialog()
        }
    }

    private fun setupLaunchAndCommunityFooter() {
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

        binding.btnDiscord.setOnClickListener {
            openExternalUrlSafely(UpdateChecker.DISCORD_INVITE_URL)
        }
        binding.btnGithub.setOnClickListener {
            openExternalUrlSafely(UpdateChecker.RELEASES_FALLBACK_URL)
        }
    }

    private fun openOfflineSkinDialog() {
        val active = viewModel.account.value
        val selectedVer = viewModel.selectedVersion.value?.id
            ?: viewModel.prefs.getSelectedVersionId()
        OfflineSkinManager.showDialog(
            activity = this,
            initialUsername = active.username,
            selectedVersionId = selectedVer,
            onSelectPngFile = {
                offlineSkinPickerLauncher.launch(arrayOf("image/png"))
            },
            onSkinChanged = { skinPath ->
                viewModel.updateOfflineSkinMetadata(skinPath)
            }
        )
    }

    private fun openModloaderInstallerDialog() {
        val currentVersion = viewModel.selectedVersion.value
        val baseHint = currentVersion?.takeIf { it.modloaderTag == null }?.id
        ModloaderInstallerDialog.show(
            activity = this,
            initialGameVersion = baseHint,
            onPickLocalForgeJar = {
                forgeInstallerPickerLauncher.launch(arrayOf("application/java-archive", "*/*"))
            },
            onModloaderInstalled = { profileId ->
                viewModel.refreshLocalVersionsAndSelect(profileId)
                updateGameInstanceCard()
            }
        )
    }

    private fun resolveActiveModContext(): Pair<String?, String?> {
        val entry = viewModel.selectedVersion.value
        val detail = viewModel.selectedDetail.value
        if (entry == null) return null to null
        val loader = when (entry.modloaderTag) {
            "FABRIC" -> "fabric"
            "FORGE" -> "forge"
            else -> null
        }
        val baseMc = detail?.inheritsFrom?.trim()?.takeIf { it.isNotBlank() }
            ?: when (loader) {
                "fabric" -> entry.id.removePrefix("fabric-loader-").substringAfter('-', entry.id)
                "forge" -> entry.id.substringBefore("-forge-")
                else -> entry.id
            }
        return baseMc to loader
    }

    private fun openModManagerDialog() {
        val (mcVersion, loader) = resolveActiveModContext()
        ModManagerDialog.show(
            context = this,
            selectedMcVersion = mcVersion,
            selectedLoader = loader,
            onAddModJarClick = {
                modJarPickerLauncher.launch(arrayOf("*/*"))
            },
            onModsChanged = {
                updateGameInstanceCard()
            }
        )
    }

    private fun openSettingsSheet() {
        SettingsBottomSheet.show(
            context = this,
            lifecycleOwner = this,
            viewModel = viewModel,
            onManualJavaInstallClick = {
                ManualJavaInstaller.showInstallDialog(this) {
                    manualJrePickerLauncher.launch(arrayOf("*/*"))
                }
            },
            onImportVirtualWinArchiveClick = {
                virtualWinEnvPickerLauncher.launch(arrayOf("*/*"))
            },
            onInstallModloaderClick = {
                openModloaderInstallerDialog()
            },
            onManageModsClick = {
                openModManagerDialog()
            }
        )
    }

    private fun openExternalUrlSafely(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No browser app installed to open link", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(this, "Unable to open link", Toast.LENGTH_SHORT).show()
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
                            }

                            is ManifestUiState.Success -> {
                                lastShownManifestError = null
                                updateLauncherMemoryLabel()
                            }

                            is ManifestUiState.Error -> {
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
                    viewModel.selectedVersion.collect {
                        updateGameInstanceCard()
                    }
                }

                launch {
                    viewModel.selectedDetail.collect {
                        updateGameInstanceCard()
                    }
                }

                launch {
                    viewModel.settings.collect {
                        updateGameInstanceCard()
                    }
                }

                launch {
                    viewModel.releaseState.collect { releaseUi ->
                        renderReleaseDrawerState(releaseUi)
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
                        renderAccountRow(acc)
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

    private fun renderReleaseDrawerState(state: ReleaseUiState) {
        when (state) {
            is ReleaseUiState.Loading -> {
                binding.viewUpdateBadgeDot.visibility = View.GONE
                binding.progressDrawerUpdates.visibility = View.VISIBLE
                binding.tvDrawerUpdateBadge.text = "Checking GitHub Releases…"
                binding.tvDrawerUpdateBadge.setTextColor(
                    ContextCompat.getColor(this, R.color.text_secondary)
                )
                binding.tvDrawerReleaseTitle.text = ""
                binding.tvDrawerReleaseDate.text = ""
                binding.tvDrawerChangelog.text = "Fetching changelog from GitHub…"
            }

            is ReleaseUiState.Loaded -> {
                val info = state.details
                latestReleaseDownloadUrl = info.htmlUrl
                binding.progressDrawerUpdates.visibility = View.GONE
                val displayTag = if (info.tagName.startsWith("v", ignoreCase = true)) {
                    info.tagName
                } else {
                    "v${info.tagName}"
                }

                if (info.isUpdateAvailable) {
                    binding.viewUpdateBadgeDot.visibility = View.VISIBLE
                    binding.tvDrawerUpdateBadge.text = "Update available: $displayTag"
                    binding.tvDrawerUpdateBadge.setTextColor(
                        ContextCompat.getColor(this, R.color.emerald_primary)
                    )
                } else {
                    binding.viewUpdateBadgeDot.visibility = View.GONE
                    binding.tvDrawerUpdateBadge.text = "Up to date ($displayTag)"
                    binding.tvDrawerUpdateBadge.setTextColor(
                        ContextCompat.getColor(this, R.color.emerald_primary)
                    )
                }

                binding.tvDrawerReleaseTitle.text = info.title
                binding.tvDrawerReleaseDate.text = if (info.publishedDate.isNotBlank()) {
                    "Published ${info.publishedDate}"
                } else {
                    ""
                }
                binding.tvDrawerChangelog.text = info.changelog
            }

            is ReleaseUiState.Unavailable -> {
                latestReleaseDownloadUrl = UpdateChecker.RELEASES_FALLBACK_URL
                binding.viewUpdateBadgeDot.visibility = View.GONE
                binding.progressDrawerUpdates.visibility = View.GONE
                binding.tvDrawerUpdateBadge.text = "Offline / Unreachable"
                binding.tvDrawerUpdateBadge.setTextColor(
                    ContextCompat.getColor(this, R.color.text_secondary)
                )
                binding.tvDrawerReleaseTitle.text = "GitHub Releases"
                binding.tvDrawerReleaseDate.text = ""
                binding.tvDrawerChangelog.text =
                    "Unable to load release notes right now. Tap Refresh or Download Latest to open GitHub Releases."
            }
        }
    }

    private fun renderAccountRow(acc: AccountModel) {
        binding.tvActiveAccountName.text = acc.username
        binding.tvActiveAccountStatus.text = if (acc.isMicrosoft) {
            "Microsoft Account"
        } else {
            "Offline Account"
        }

        val skinFile = OfflineSkinManager.skinFile(this)
        val headBitmap = if (!acc.isMicrosoft && skinFile.exists()) {
            OfflineSkinManager.extractCrispHeadBitmap(skinFile)
        } else {
            null
        }
        if (headBitmap != null) {
            binding.ivMainAccountHead.setImageBitmap(headBitmap)
        } else {
            binding.ivMainAccountHead.setImageResource(R.drawable.ic_skin_head)
        }
    }

    private fun updateLauncherMemoryLabel() {
        val launcherMb = viewModel.getCurrentLauncherMemoryMb()
        binding.tvLauncherMemory.text = "${launcherMb}MB RAM"
    }

    private fun updateGameInstanceCard() {
        updateLauncherMemoryLabel()
        val entry = viewModel.selectedVersion.value
        val detail = viewModel.selectedDetail.value
        val settings = viewModel.settings.value
        val runtime = viewModel.resolveRuntimeForSelection()

        val effectiveRamMb = if (settings.isUltraLowEndModeEnabled) {
            PotatoModeManager.ULTRA_LOW_XMX_MB
        } else {
            settings.allocatedRamMb
        }
        val ramGb = effectiveRamMb / 1024.0
        binding.chipRamStatus.text = String.format(Locale.US, "RAM: %.1f GB", ramGb)

        val potatoOn = settings.isUltraLowEndModeEnabled
        binding.chipPotatoStatus.text = if (potatoOn) "Potato Mode: ON" else "Potato Mode: OFF"
        binding.chipPotatoStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (potatoOn) R.color.emerald_primary else R.color.text_secondary
            )
        )

        val activeMods = ModManagerDialog.countActiveMods(this)
        binding.btnManageMods.text = getString(R.string.btn_mods_count, activeMods)

        val isVirtualWin = settings.executionBackend == ExecutionBackend.VIRTUAL_WINDOWS_MOJO
        val loaderTag = entry?.modloaderTag ?: "Vanilla"
        val requiredJava = if (entry != null) {
            settings.javaRuntimeOverride?.majorVersion
                ?: JavaRuntimeManager.getRequiredJavaVersion(entry.id, detail?.javaVersion?.majorVersion)
        } else {
            settings.javaRuntimeOverride?.majorVersion ?: 21
        }
        binding.tvSelectedRuntimeBadge.text = when {
            isVirtualWin -> {
                val abi = com.example.engine.RuntimeUrls.normalizeAbiFolder()
                if (abi == "arm64-v8a") "Wine + Box64 • $loaderTag" else "Wine ($abi) • $loaderTag"
            }
            settings.javaRuntimeOverride != null -> "JRE $requiredJava • $loaderTag (Locked)"
            else -> "JRE $requiredJava • $loaderTag"
        }

        if (entry == null) {
            binding.tvSelectedVersionTitle.text = "Select a Minecraft version"
            binding.tvSelectedRuntimeWarning.visibility = View.GONE
            return
        }

        val titlePrefix = entry.modloaderTag ?: entry.category.displayLabel
        binding.tvSelectedVersionTitle.text = "$titlePrefix ${entry.id}"
        if (isVirtualWin) {
            val winStatus = VirtualWinEnvManager(this).inspectStatus()
            if (!winStatus.isSupportedAbi) {
                binding.tvSelectedRuntimeWarning.visibility = View.VISIBLE
                binding.tvSelectedRuntimeWarning.text =
                    "Virtual Windows Env requires 64-bit ABI (arm64-v8a / x86_64) — switch to Native Runtime"
            } else {
                binding.tvSelectedRuntimeWarning.visibility = View.GONE
            }
        } else {
            val is32BitIncompatible = JavaRuntimeManager(this).is32BitDevice() && runtime != JvmRuntime.JAVA_8
            if (is32BitIncompatible) {
                binding.tvSelectedRuntimeWarning.visibility = View.VISIBLE
                binding.tvSelectedRuntimeWarning.text =
                    "32-bit ABI: ${runtime.displayName} unsupported — pick MC ≤ 1.16.5 (JRE 8)"
            } else {
                binding.tvSelectedRuntimeWarning.visibility = View.GONE
            }
        }

        val installed = viewModel.repository.isVersionInstalled(entry.id)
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
        if (settings.executionBackend == ExecutionBackend.VIRTUAL_WINDOWS_MOJO) {
            val winStatus = VirtualWinEnvManager(this).inspectStatus()
            if (!winStatus.isReady) {
                JvmBridge.resetLatestLog(
                    this,
                    "=== kngoLauncher Virtual Windows Pre-Launch Check Failed (${detail.id}) ==="
                )
                if (!runtimeFetchError.isNullOrBlank()) {
                    JvmBridge.appendLatestLog(this, "Virtual Env Fetch Error: $runtimeFetchError")
                }
                JvmBridge.appendLatestLog(this, winStatus.formatReport())
                val details = buildString {
                    if (!runtimeFetchError.isNullOrBlank()) {
                        appendLine(runtimeFetchError)
                        appendLine()
                    }
                    append(winStatus.formatReport())
                }
                ErrorDialogManager.showError(
                    context = this,
                    errorCode = runtimeErrorCode ?: ErrorCode.ERR_601,
                    title = ErrorCode.ERR_601.defaultTitle,
                    throwableOrMessage = details,
                    neutralButtonLabel = getString(R.string.btn_import_virtual_env),
                    onNeutralClick = {
                        virtualWinEnvPickerLauncher.launch(arrayOf("*/*"))
                    }
                )
                return
            }
            startGameActivity(detail, runtime, account, killLauncher = settings.killLauncherOnLaunch)
            return
        }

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
        val gameDir = VersionInstaller.resolveMinecraftDir(this)
        runCatching {
            OfflineSkinManager.prepareSkinPackForLaunch(
                context = this,
                minecraftDir = gameDir,
                isOfflineAccount = !account.isMicrosoft
            )
        }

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
            appendLine("Detected CPU ABI: ${preflight.detectedPrimaryAbi} (Supported: ${preflight.supportedAbis.joinToString().ifBlank { "unknown" }})")
            if (!runtimeFetchError.isNullOrBlank()) {
                appendLine()
                appendLine("Runtime Download / Resolution Error:")
                appendLine(" • $runtimeFetchError")
            }
            appendLine()
            append(preflight.formatReport())
        }
        ErrorDialogManager.showError(
            context = this,
            errorCode = errorCode,
            title = "Missing Runtime / Native Libraries",
            throwableOrMessage = report,
            neutralButtonLabel = "Manual Java Install",
            onNeutralClick = {
                ManualJavaInstaller.showInstallDialog(this) {
                    manualJrePickerLauncher.launch(arrayOf("*/*"))
                }
            }
        )
    }
}
