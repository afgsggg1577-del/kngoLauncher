package com.example.ui

import android.app.Application
import android.net.Uri
import android.os.Debug
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ErrorCode
import com.example.LauncherApp
import com.example.LauncherModuleException
import com.example.data.local.AccountRepository
import com.example.data.model.AccountModel
import com.example.data.model.DownloadProgress
import com.example.data.model.ExecutionBackend
import com.example.data.model.JvmRuntime
import com.example.data.model.LauncherSettings
import com.example.data.model.VersionCategory
import com.example.data.model.VersionDetail
import com.example.data.model.VersionEntry
import com.example.data.remote.DeviceCodePrompt
import com.example.data.remote.LatestReleaseDetails
import com.example.data.remote.MicrosoftAuthManager
import com.example.data.remote.MojangRepository
import com.example.data.remote.UpdateChecker
import com.example.engine.AssetDownloader
import com.example.engine.JavaRuntimeManager
import com.example.engine.PojavComponentFetcher
import com.example.engine.VersionInstaller
import com.example.engine.VirtualWinEnvManager
import com.example.engine.VirtualWinEnvStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed class ReleaseUiState {
    data object Loading : ReleaseUiState()
    data class Loaded(val details: LatestReleaseDetails) : ReleaseUiState()
    data object Unavailable : ReleaseUiState()
}

sealed class ManifestUiState {
    data object Loading : ManifestUiState()
    data class Success(
        val allVersions: List<VersionEntry>,
        val filteredVersions: List<VersionEntry>,
        val latestRelease: String,
        val latestSnapshot: String
    ) : ManifestUiState()

    data class Error(
        val message: String,
        val errorCode: ErrorCode = ErrorCode.ERR_101,
        val throwable: Throwable? = null
    ) : ManifestUiState()
}

sealed class MsAuthUiState {
    data object Idle : MsAuthUiState()
    data object RequestingCode : MsAuthUiState()
    data class WaitingForUser(val prompt: DeviceCodePrompt) : MsAuthUiState()
    data object Verifying : MsAuthUiState()
    data class Authenticated(val profile: AccountModel) : MsAuthUiState()
    data class Failed(
        val error: String,
        val errorCode: ErrorCode = ErrorCode.ERR_301,
        val throwable: Throwable? = null
    ) : MsAuthUiState()
}

class LauncherViewModel(application: Application) : AndroidViewModel(application) {

    private val app: LauncherApp
        get() = getApplication()
    val prefs = app.preferences
    val repository = MojangRepository(app, app.okHttpClient, app.moshi)
    private val assetDownloader = AssetDownloader(app.okHttpClient)
    private val componentFetcher = PojavComponentFetcher(app, app.moshi)
    val versionInstaller = VersionInstaller(app, app.okHttpClient, app.moshi, assetDownloader)
    val accountRepository = AccountRepository(app, app.moshi)
    private val authManager = MicrosoftAuthManager(app.okHttpClient)

    private val _manifestState = MutableStateFlow<ManifestUiState>(ManifestUiState.Loading)
    val manifestState: StateFlow<ManifestUiState> = _manifestState.asStateFlow()

    private val _selectedCategory = MutableStateFlow(VersionCategory.ALL)
    val selectedCategory: StateFlow<VersionCategory> = _selectedCategory.asStateFlow()

    private val _searchQuery = MutableStateFlow("")

    private val _selectedVersion = MutableStateFlow<VersionEntry?>(null)
    val selectedVersion: StateFlow<VersionEntry?> = _selectedVersion.asStateFlow()

    private val _selectedDetail = MutableStateFlow<VersionDetail?>(null)
    val selectedDetail: StateFlow<VersionDetail?> = _selectedDetail.asStateFlow()

    private val _settings = MutableStateFlow(prefs.getSettings())
    val settings: StateFlow<LauncherSettings> = _settings.asStateFlow()

    private val _savedAccounts = MutableStateFlow(accountRepository.getAllAccounts())
    val savedAccounts: StateFlow<List<AccountModel>> = _savedAccounts.asStateFlow()

    private val _account = MutableStateFlow(accountRepository.getActiveAccount())
    val account: StateFlow<AccountModel> = _account.asStateFlow()

    private val _msAuthState = MutableStateFlow<MsAuthUiState>(MsAuthUiState.Idle)
    val msAuthState: StateFlow<MsAuthUiState> = _msAuthState.asStateFlow()

    private val _releaseState = MutableStateFlow<ReleaseUiState>(ReleaseUiState.Loading)
    val releaseState: StateFlow<ReleaseUiState> = _releaseState.asStateFlow()

    val downloadProgress: StateFlow<DownloadProgress> = versionInstaller.progress

    private var downloadJob: Job? = null
    private var bootstrapJob: Job? = null
    private var pollJob: Job? = null
    private var cachedVersions: List<VersionEntry> = emptyList()
    private var latestRelease: String = ""
    private var latestSnapshot: String = ""

    init {
        loadManifest(forceRefresh = false)
        refreshLatestReleaseInfo(com.example.BuildConfig.VERSION_NAME)
    }

    fun refreshLatestReleaseInfo(currentVersionName: String = com.example.BuildConfig.VERSION_NAME) {
        viewModelScope.launch {
            _releaseState.value = ReleaseUiState.Loading
            val details = UpdateChecker.fetchLatestReleaseDetails(currentVersionName)
            _releaseState.value = if (details != null) {
                ReleaseUiState.Loaded(details)
            } else {
                ReleaseUiState.Unavailable
            }
        }
    }

    fun ensureComponentsOnFirstLaunch(
        onError: (ErrorCode, String, Throwable?) -> Unit = { _, _, _ -> }
    ) {
        if (_settings.value.executionBackend == ExecutionBackend.VIRTUAL_WINDOWS_MOJO) return
        if (prefs.hasAttemptedV3ComponentBootstrap()) return
        val defaultRuntime = if (componentFetcher.is32BitDevice()) JvmRuntime.JAVA_8 else JvmRuntime.JAVA_21
        if (componentFetcher.hasAllCoreComponents(defaultRuntime)) {
            prefs.markV3ComponentBootstrapAttempted()
            return
        }
        if (bootstrapJob?.isActive == true) return
        prefs.markV3ComponentBootstrapAttempted()

        bootstrapJob = viewModelScope.launch {
            componentFetcher.ensureDefaultComponentsOnFirstLaunch { progressState ->
                assetDownloader.publishStatus(progressState)
            }.onFailure { err ->
                val code = (err as? LauncherModuleException)?.errorCode ?: ErrorCode.ERR_201
                onError(
                    code,
                    err.message ?: "Failed to fetch PojavLauncher runtime components",
                    err
                )
            }
        }
    }

    fun loadManifest(forceRefresh: Boolean) {
        viewModelScope.launch {
            _manifestState.value = ManifestUiState.Loading
            runCatching {
                repository.fetchVersionManifest(forceRefresh)
            }.onSuccess { manifest ->
                cachedVersions = manifest.versions
                latestRelease = manifest.latest.release
                latestSnapshot = manifest.latest.snapshot
                applyFilter()

                val savedId = prefs.getSelectedVersionId() ?: manifest.latest.release
                val initial = cachedVersions.firstOrNull { it.id == savedId }
                    ?: cachedVersions.firstOrNull()
                if (initial != null) {
                    selectVersion(initial)
                }
            }.onFailure { err ->
                _manifestState.value = ManifestUiState.Error(
                    message = err.message ?: "Unable to fetch Mojang version manifest",
                    errorCode = ErrorCode.ERR_101,
                    throwable = err
                )
            }
        }
    }

    fun refreshLocalVersionsAndSelect(targetVersionId: String? = null) {
        viewModelScope.launch {
            runCatching {
                repository.fetchVersionManifest(forceRefresh = false)
            }.onSuccess { manifest ->
                cachedVersions = manifest.versions
                latestRelease = manifest.latest.release
                latestSnapshot = manifest.latest.snapshot
                applyFilter()
                if (!targetVersionId.isNullOrBlank()) {
                    cachedVersions.firstOrNull { it.id == targetVersionId }?.let { entry ->
                        selectVersion(entry)
                    }
                }
            }
        }
    }

    fun setCategory(category: VersionCategory) {
        _selectedCategory.value = category
        applyFilter()
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        applyFilter()
    }

    private fun applyFilter() {
        if (cachedVersions.isEmpty()) return
        val filtered = repository.filterVersions(
            versions = cachedVersions,
            category = _selectedCategory.value,
            query = _searchQuery.value
        )
        _manifestState.value = ManifestUiState.Success(
            allVersions = cachedVersions,
            filteredVersions = filtered,
            latestRelease = latestRelease,
            latestSnapshot = latestSnapshot
        )
    }

    fun selectVersion(entry: VersionEntry) {
        _selectedVersion.value = entry
        prefs.setSelectedVersionId(entry.id)
        _selectedDetail.value = null
        viewModelScope.launch {
            runCatching { repository.fetchVersionDetail(entry) }
                .onSuccess { detail ->
                    if (_selectedVersion.value?.id == entry.id) {
                        _selectedDetail.value = detail
                    }
                }
        }
    }

    fun resolveRuntimeForSelection(): JvmRuntime {
        _settings.value.javaRuntimeOverride?.let { return it }
        val entry = _selectedVersion.value ?: return JvmRuntime.JAVA_21
        val detail = _selectedDetail.value
        return JavaRuntimeManager.selectRuntimeForVersion(
            versionId = entry.id,
            versionType = entry.type,
            manifestJavaMajor = detail?.javaVersion?.majorVersion
        )
    }

    /**
     * Installs required game files, auto-fetches PojavLauncher JRE & GL4ES/LWJGL natives
     * if missing, and silently refreshes expired Microsoft tokens before launch.
     */
    fun downloadAndLaunch(
        onAuthError: (ErrorCode, String, Throwable?) -> Unit = { _, _, _ -> },
        onInstallError: (ErrorCode, String, Throwable?) -> Unit = { _, _, _ -> },
        onReadyToLaunch: (VersionDetail, JvmRuntime, AccountModel, String?, ErrorCode?) -> Unit
    ) {
        val entry = _selectedVersion.value ?: return
        if (downloadJob?.isActive == true) return

        downloadJob = viewModelScope.launch {
            // Silently refresh Microsoft token if expired before starting game process
            val currentAcc = accountRepository.getActiveAccount()
            val freshAccResult = authManager.ensureFreshAccountForLaunch(currentAcc, accountRepository)
            val validAccount = freshAccResult.getOrElse { err ->
                onAuthError(
                    ErrorCode.ERR_301,
                    err.message ?: "Microsoft session refresh failed",
                    err
                )
                return@launch
            }
            refreshAccountFlows()

            val installResult = versionInstaller.installVersion(
                entry = entry,
                assetObjectLimit = 0,
                runtimeOverride = _settings.value.javaRuntimeOverride,
                executionBackend = _settings.value.executionBackend
            )
            installResult.onSuccess { pkg ->
                _selectedDetail.value = pkg.detail
                onReadyToLaunch(
                    pkg.detail,
                    pkg.requiredRuntime,
                    validAccount,
                    pkg.runtimeFetchError,
                    pkg.runtimeErrorCode
                )
            }.onFailure { err ->
                val code = (err as? LauncherModuleException)?.errorCode
                    ?: LauncherApp.classifyThrowable(err)
                onInstallError(
                    code,
                    err.message ?: "Failed to prepare version ${entry.id}",
                    err
                )
            }
        }
    }

    fun importVirtualWinArchive(
        uri: Uri,
        onComplete: (Result<VirtualWinEnvStatus>) -> Unit = {}
    ) {
        viewModelScope.launch {
            val envManager = VirtualWinEnvManager(app)
            val result = envManager.importFromUri(uri) { progressState ->
                assetDownloader.publishStatus(progressState)
            }
            result.onSuccess { status ->
                assetDownloader.publishStatus(
                    DownloadProgress(
                        isDownloading = false,
                        completedFiles = 1,
                        totalFiles = 1,
                        downloadedBytes = 1L,
                        totalBytes = 1L,
                        statusMessage = status.summaryLabel
                    )
                )
            }.onFailure { err ->
                assetDownloader.publishStatus(
                    DownloadProgress(
                        isDownloading = false,
                        statusMessage = "[ERR-601] ${err.message?.lineSequence()?.firstOrNull().orEmpty()}"
                    )
                )
            }
            onComplete(result)
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        bootstrapJob?.cancel()
        bootstrapJob = null
    }

    fun updateSettings(transform: (LauncherSettings) -> LauncherSettings) {
        val updated = transform(_settings.value)
        _settings.value = updated
        prefs.saveSettings(updated)
    }

    fun activateOfflineProfile(username: String): Result<AccountModel> {
        val result = accountRepository.createOfflineAccount(username)
        result.onSuccess { refreshAccountFlows() }
        return result
    }

    fun switchAccount(accountId: String) {
        accountRepository.setActiveAccount(accountId)
        refreshAccountFlows()
    }

    fun removeAccount(accountId: String) {
        accountRepository.removeAccount(accountId)
        refreshAccountFlows()
    }

    fun updateOfflineSkinMetadata(skinPath: String?) {
        accountRepository.updateOfflineAccountSkin(skinPath)
        refreshAccountFlows()
    }

    fun startMicrosoftDeviceCodeLogin(autoPoll: Boolean = true) {
        pollJob?.cancel()
        viewModelScope.launch {
            _msAuthState.value = MsAuthUiState.RequestingCode
            authManager.requestDeviceCode()
                .onSuccess { prompt ->
                    _msAuthState.value = MsAuthUiState.WaitingForUser(prompt)
                    if (autoPoll) beginBackgroundPoll(prompt)
                }
                .onFailure { err ->
                    _msAuthState.value = MsAuthUiState.Failed(
                        error = err.message ?: "OAuth error",
                        errorCode = ErrorCode.ERR_301,
                        throwable = err
                    )
                }
        }
    }

    fun beginBackgroundPoll(prompt: DeviceCodePrompt) {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            authManager.pollUntilSignedIn(prompt)
                .onSuccess { profile ->
                    accountRepository.upsertAndActivate(profile)
                    refreshAccountFlows()
                    _msAuthState.value = MsAuthUiState.Authenticated(profile)
                }
                .onFailure { err ->
                    if (_msAuthState.value !is MsAuthUiState.Authenticated) {
                        _msAuthState.value = MsAuthUiState.Failed(
                            error = err.message ?: "Sign-in pending",
                            errorCode = ErrorCode.ERR_301,
                            throwable = err
                        )
                    }
                }
        }
    }

    fun completeMicrosoftDeviceCodeLogin(deviceCode: String) {
        pollJob?.cancel()
        viewModelScope.launch {
            _msAuthState.value = MsAuthUiState.Verifying
            authManager.completeDeviceCodeNow(deviceCode)
                .onSuccess { profile ->
                    accountRepository.upsertAndActivate(profile)
                    refreshAccountFlows()
                    _msAuthState.value = MsAuthUiState.Authenticated(profile)
                }
                .onFailure { err ->
                    _msAuthState.value = MsAuthUiState.Failed(
                        error = err.message ?: "Verification failed",
                        errorCode = ErrorCode.ERR_301,
                        throwable = err
                    )
                }
        }
    }

    private fun refreshAccountFlows() {
        _savedAccounts.value = accountRepository.getAllAccounts()
        _account.value = accountRepository.getActiveAccount()
    }

    fun getDeviceTotalRamMb(): Int = app.getTotalDeviceRamMb()

    fun getCurrentLauncherMemoryMb(): Int {
        val runtime = Runtime.getRuntime()
        val javaHeapMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)
        val nativeHeapMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
        return (javaHeapMb + nativeHeapMb).toInt().coerceAtLeast(1)
    }
}
