package com.example.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.ErrorCode
import com.example.ErrorDialogManager
import com.example.LauncherModuleException
import com.example.R
import com.example.databinding.DialogModsBinding
import com.example.databinding.ItemModBinding
import com.example.databinding.ItemOnlineModBinding
import com.example.engine.ModrinthBrowser
import com.example.engine.ModrinthModItem
import com.example.engine.VersionInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.lang.ref.WeakReference
import java.util.Locale

data class ModFileItem(
    val file: File,
    val displayName: String,
    val sizeBytes: Long,
    val isEnabled: Boolean
)

internal data class OnlineModRowUi(
    val mod: ModrinthModItem,
    val isInstalled: Boolean,
    val downloadPercent: Int? = null
)

/**
 * Ultra-lightweight Mod Manager (`dialog_mods.xml`) operating directly on `<minecraftDir>/mods/`
 * with zero database overhead:
 * - Tab 1 (Installed Mods): Lists `.jar` (enabled) and `.jar.disabled` (disabled) files with
 *   instant file-rename toggling and one-tap deletion.
 * - Tab 2 (Browse Online Mods): Searches thousands of mods via Modrinth's free REST API with
 *   automatic loader/version facets, pagination, and SHA-1 verified `.jar` downloads.
 * - Imports external `.jar` files via streaming 16KB I/O (`OpenMultipleDocuments`) and
 *   exposes the accessible `Android/data/<pkg>/files/.minecraft/mods/` path with Copy Path.
 */
object ModManagerDialog {

    private const val DISABLED_SUFFIX = ".disabled"
    private const val STREAM_BUFFER_BYTES = 16 * 1024

    private var activeRefreshRef: WeakReference<() -> Unit>? = null

    fun modsDir(context: Context): File =
        File(VersionInstaller.resolveMinecraftDir(context), "mods").apply { mkdirs() }

    fun formatAccessibleModsPath(dir: File): String {
        val raw = dir.absolutePath
        val marker = "Android/data/"
        val idx = raw.indexOf(marker)
        return if (idx >= 0) {
            "${raw.substring(idx).trimEnd('/')}/"
        } else {
            "${raw.trimEnd('/')}/"
        }
    }

    fun listMods(context: Context): List<ModFileItem> = listMods(modsDir(context))

    fun listMods(dir: File): List<ModFileItem> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val files = dir.listFiles().orEmpty()
        return files.mapNotNull { file ->
            if (!file.isFile) return@mapNotNull null
            val lower = file.name.lowercase(Locale.US)
            when {
                lower.endsWith(".jar") -> ModFileItem(
                    file = file,
                    displayName = file.name,
                    sizeBytes = file.length(),
                    isEnabled = true
                )
                lower.endsWith(".jar$DISABLED_SUFFIX") -> ModFileItem(
                    file = file,
                    displayName = file.name.dropLast(DISABLED_SUFFIX.length),
                    sizeBytes = file.length(),
                    isEnabled = false
                )
                else -> null
            }
        }.sortedWith(
            compareByDescending<ModFileItem> { it.isEnabled }
                .thenBy { it.displayName.lowercase(Locale.US) }
        )
    }

    fun countActiveMods(context: Context): Int = countActiveMods(modsDir(context))

    fun countActiveMods(dir: File): Int {
        if (!dir.exists() || !dir.isDirectory) return 0
        return dir.listFiles()?.count {
            it.isFile && it.name.lowercase(Locale.US).endsWith(".jar")
        } ?: 0
    }

    fun toggleModEnabled(item: ModFileItem): Result<ModFileItem> = runCatching {
        val current = item.file
        if (!current.exists()) {
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Mod file no longer exists: ${current.name}"
            )
        }
        val parent = current.parentFile
            ?: throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Missing mods directory for ${current.name}"
            )
        val targetName = if (item.isEnabled) {
            "${current.name}$DISABLED_SUFFIX"
        } else if (current.name.lowercase(Locale.US).endsWith(".jar$DISABLED_SUFFIX")) {
            current.name.dropLast(DISABLED_SUFFIX.length)
        } else {
            current.name
        }
        val targetFile = File(parent, targetName)
        if (targetFile.exists() && targetFile.absolutePath != current.absolutePath) {
            targetFile.delete()
        }
        if (!current.renameTo(targetFile)) {
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_501,
                message = "Unable to rename ${current.name} -> $targetName"
            )
        }
        ModFileItem(
            file = targetFile,
            displayName = if (targetFile.name.lowercase(Locale.US).endsWith(".jar$DISABLED_SUFFIX")) {
                targetFile.name.dropLast(DISABLED_SUFFIX.length)
            } else {
                targetFile.name
            },
            sizeBytes = targetFile.length(),
            isEnabled = !item.isEnabled
        )
    }

    fun deleteMod(item: ModFileItem): Boolean =
        !item.file.exists() || item.file.delete()

    fun importModStream(modsDir: File, rawFileName: String, input: InputStream): Result<File> =
        runCatching {
            modsDir.mkdirs()
            val sanitizedName = rawFileName
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(Regex("[\\r\\n\\u0000]"), "")
                .trim()
                .ifBlank { "mod_${System.currentTimeMillis()}.jar" }
            val finalName = if (sanitizedName.lowercase(Locale.US).endsWith(".jar")) {
                sanitizedName
            } else {
                "$sanitizedName.jar"
            }

            val dest = File(modsDir, finalName)
            val tempDest = File(modsDir, "$finalName.tmp")
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var totalBytes = 0L
            var header0 = -1
            var header1 = -1

            BufferedInputStream(input, STREAM_BUFFER_BYTES).use { buffered ->
                FileOutputStream(tempDest).use { out ->
                    while (true) {
                        val read = buffered.read(buffer)
                        if (read == -1) break
                        if (totalBytes == 0L && read >= 2) {
                            header0 = buffer[0].toInt() and 0xFF
                            header1 = buffer[1].toInt() and 0xFF
                        }
                        out.write(buffer, 0, read)
                        totalBytes += read
                    }
                }
            }

            if (totalBytes < 4L || header0 != 0x50 || header1 != 0x4B) {
                tempDest.delete()
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_501,
                    message = "Selected file '$sanitizedName' is not a valid Minecraft .jar mod archive (missing PK header)."
                )
            }

            if (dest.exists()) dest.delete()
            if (!tempDest.renameTo(dest)) {
                tempDest.copyTo(dest, overwrite = true)
                tempDest.delete()
            }
            dest
        }

    fun importModsFromUris(context: Context, uris: List<Uri>): Result<List<File>> = runCatching {
        val dir = modsDir(context)
        val imported = mutableListOf<File>()
        for (uri in uris) {
            val fileName = queryUriFileName(context, uri) ?: "mod_${System.currentTimeMillis()}.jar"
            val stream = context.contentResolver.openInputStream(uri)
                ?: throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_501,
                    message = "Cannot read selected mod file: $fileName"
                )
            val file = stream.use { importModStream(dir, fileName, it).getOrThrow() }
            imported.add(file)
        }
        imported
    }

    fun notifyModsImported() {
        activeRefreshRef?.get()?.invoke()
    }

    fun show(
        context: Context,
        selectedMcVersion: String? = null,
        selectedLoader: String? = null,
        openOnlineTabInitially: Boolean = false,
        onAddModJarClick: () -> Unit,
        onModsChanged: () -> Unit = {}
    ) {
        val binding = DialogModsBinding.inflate(LayoutInflater.from(context))
        val dialog = AlertDialog.Builder(context)
            .setView(binding.root)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dir = modsDir(context)
        val normalizedLoader = ModrinthBrowser.normalizeLoaderFilter(selectedLoader)
        val cleanMcVersion = selectedMcVersion?.trim()?.takeIf { it.isNotEmpty() }

        binding.tvModsDirectoryPath.text = formatAccessibleModsPath(dir)
        binding.btnCopyModsPath.setOnClickListener {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("kngoLauncher Mods Path", dir.absolutePath))
            Toast.makeText(
                context,
                context.getString(R.string.toast_mods_path_copied, dir.absolutePath),
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.tvOnlineFilterBadge.text = when {
            normalizedLoader != null && cleanMcVersion != null -> {
                val loaderLabel = normalizedLoader.replaceFirstChar { it.uppercase() }
                "Modrinth • $cleanMcVersion • $loaderLabel"
            }
            normalizedLoader != null -> {
                val loaderLabel = normalizedLoader.replaceFirstChar { it.uppercase() }
                "Modrinth • $loaderLabel Mods"
            }
            else -> "Modrinth • All Popular Mods (Vanilla)"
        }

        // Local Installed Mods Adapter
        lateinit var localAdapter: ModAdapter
        val onlineMods = mutableListOf<ModrinthModItem>()
        val installedProjectIds = ModrinthBrowser.loadInstalledProjectIds(dir).toMutableSet()
        val downloadProgressMap = mutableMapOf<String, Int>()
        lateinit var onlineAdapter: OnlineModAdapter

        var currentQuery = ""
        var currentOffset = 0
        var totalHits = 0
        var hasMore = false
        var isSearching = false
        var hasLoadedOnlineOnce = false
        var searchJob: Job? = null
        var debounceJob: Job? = null

        fun refreshOnlineAdapter() {
            val rows = onlineMods.map { mod ->
                val isInstalled = installedProjectIds.contains(mod.projectId) ||
                    isModAlreadyPresentBySlug(dir, mod.slug)
                OnlineModRowUi(
                    mod = mod,
                    isInstalled = isInstalled,
                    downloadPercent = downloadProgressMap[mod.projectId]
                )
            }
            onlineAdapter.submitList(rows)
        }

        fun refreshInstalledList() {
            val items = listMods(dir)
            val activeCount = items.count { it.isEnabled }
            binding.tvModsCountBadge.text = "$activeCount ACTIVE"
            binding.tabInstalledMods.text = context.getString(
                R.string.tab_installed_mods_count,
                items.size
            )
            binding.tvModsEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            localAdapter.submitList(items)

            // Sync Modrinth installed indicator if user deleted a file locally
            installedProjectIds.clear()
            installedProjectIds.addAll(ModrinthBrowser.loadInstalledProjectIds(dir))
            refreshOnlineAdapter()
            onModsChanged()
        }

        fun fetchOnlinePage(reset: Boolean) {
            if (!reset && (isSearching || !hasMore)) return
            if (reset) {
                searchJob?.cancel()
                currentOffset = 0
                totalHits = 0
                hasMore = false
            }
            isSearching = true
            hasLoadedOnlineOnce = true
            binding.progressOnlineMods.visibility = View.VISIBLE
            binding.tvOnlineEmpty.visibility = View.GONE
            binding.btnLoadMoreOnlineMods.visibility = View.GONE

            val requestOffset = if (reset) 0 else currentOffset
            searchJob = dialogScope.launch {
                val result = ModrinthBrowser.searchMods(
                    query = currentQuery,
                    mcVersion = cleanMcVersion,
                    loader = normalizedLoader,
                    offset = requestOffset,
                    limit = ModrinthBrowser.PAGE_LIMIT
                )
                isSearching = false
                binding.progressOnlineMods.visibility = View.GONE

                result.onSuccess { page ->
                    if (reset) {
                        onlineMods.clear()
                    }
                    val existingIds = onlineMods.asSequence().map { it.projectId }.toHashSet()
                    page.items.forEach { item ->
                        if (existingIds.add(item.projectId)) {
                            onlineMods.add(item)
                        }
                    }
                    currentOffset = page.nextOffset
                    totalHits = page.totalHits
                    hasMore = page.hasMore

                    refreshOnlineAdapter()
                    binding.tvOnlineEmpty.visibility =
                        if (onlineMods.isEmpty()) View.VISIBLE else View.GONE
                    if (onlineMods.isEmpty()) {
                        binding.tvOnlineEmpty.text = context.getString(R.string.online_mods_empty)
                    }
                    if (hasMore) {
                        binding.btnLoadMoreOnlineMods.visibility = View.VISIBLE
                        binding.btnLoadMoreOnlineMods.text = context.getString(
                            R.string.btn_load_more_mods_count,
                            onlineMods.size,
                            totalHits
                        )
                    } else {
                        binding.btnLoadMoreOnlineMods.visibility = View.GONE
                    }
                }.onFailure { err ->
                    if (onlineMods.isEmpty()) {
                        binding.tvOnlineEmpty.visibility = View.VISIBLE
                        binding.tvOnlineEmpty.text = context.getString(
                            R.string.online_mods_error_state,
                            err.message ?: "Network error"
                        )
                    }
                    ErrorDialogManager.showError(
                        context = context,
                        errorCode = ErrorCode.ERR_501,
                        title = ErrorCode.ERR_501.defaultTitle,
                        throwableOrMessage = err
                    )
                }
            }
        }

        fun selectTab(isOnline: Boolean) {
            binding.containerInstalledMods.visibility = if (isOnline) View.GONE else View.VISIBLE
            binding.containerOnlineMods.visibility = if (isOnline) View.VISIBLE else View.GONE

            if (isOnline) {
                binding.tabOnlineMods.setBackgroundResource(R.drawable.bg_pill_emerald)
                binding.tabOnlineMods.setTextColor(
                    ContextCompat.getColor(context, R.color.emerald_primary)
                )
                binding.tabInstalledMods.setBackgroundResource(android.R.color.transparent)
                binding.tabInstalledMods.setTextColor(
                    ContextCompat.getColor(context, R.color.text_secondary)
                )
                if (!hasLoadedOnlineOnce) {
                    fetchOnlinePage(reset = true)
                }
            } else {
                binding.tabInstalledMods.setBackgroundResource(R.drawable.bg_pill_emerald)
                binding.tabInstalledMods.setTextColor(
                    ContextCompat.getColor(context, R.color.emerald_primary)
                )
                binding.tabOnlineMods.setBackgroundResource(android.R.color.transparent)
                binding.tabOnlineMods.setTextColor(
                    ContextCompat.getColor(context, R.color.text_secondary)
                )
            }
        }

        localAdapter = ModAdapter(
            onToggle = { item ->
                toggleModEnabled(item)
                    .onSuccess { refreshInstalledList() }
                    .onFailure { err ->
                        refreshInstalledList()
                        ErrorDialogManager.showError(
                            context = context,
                            errorCode = ErrorCode.ERR_501,
                            title = ErrorCode.ERR_501.defaultTitle,
                            throwableOrMessage = err
                        )
                    }
            },
            onDelete = { item ->
                AlertDialog.Builder(context)
                    .setTitle(R.string.delete_mod_title)
                    .setMessage(context.getString(R.string.delete_mod_message, item.displayName))
                    .setPositiveButton(R.string.btn_delete) { _, _ ->
                        deleteMod(item)
                        refreshInstalledList()
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }
        )

        onlineAdapter = OnlineModAdapter(
            onInstallClick = { mod ->
                if (downloadProgressMap.containsKey(mod.projectId)) return@OnlineModAdapter
                if (installedProjectIds.contains(mod.projectId) ||
                    isModAlreadyPresentBySlug(dir, mod.slug)
                ) {
                    Toast.makeText(
                        context,
                        "${mod.title} is already in .minecraft/mods/",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@OnlineModAdapter
                }
                downloadProgressMap[mod.projectId] = 5
                refreshOnlineAdapter()

                dialogScope.launch {
                    val installResult = ModrinthBrowser.downloadAndInstallModToDir(
                        modsDir = dir,
                        projectId = mod.projectId,
                        mcVersion = cleanMcVersion,
                        loader = normalizedLoader
                    ) { pct, _ ->
                        dialogScope.launch {
                            downloadProgressMap[mod.projectId] = pct
                            refreshOnlineAdapter()
                        }
                    }
                    downloadProgressMap.remove(mod.projectId)
                    installResult.onSuccess { res ->
                        installedProjectIds.add(res.projectId)
                        refreshInstalledList()
                        refreshOnlineAdapter()
                        Toast.makeText(
                            context,
                            "Installed ${res.file.name}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }.onFailure { err ->
                        refreshOnlineAdapter()
                        ErrorDialogManager.showError(
                            context = context,
                            errorCode = ErrorCode.ERR_501,
                            title = ErrorCode.ERR_501.defaultTitle,
                            throwableOrMessage = err
                        )
                    }
                }
            }
        )

        binding.recyclerMods.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = localAdapter
        }

        val onlineLayoutManager = LinearLayoutManager(context)
        binding.recyclerOnlineMods.apply {
            layoutManager = onlineLayoutManager
            adapter = onlineAdapter
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0 || isSearching || !hasMore) return
                    val lastVisible = onlineLayoutManager.findLastVisibleItemPosition()
                    if (lastVisible >= onlineMods.size - 4) {
                        fetchOnlinePage(reset = false)
                    }
                }
            })
        }

        binding.etOnlineModSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString().orEmpty()
                binding.btnClearOnlineSearch.visibility =
                    if (text.isNotEmpty()) View.VISIBLE else View.GONE
                val trimmed = text.trim()
                if (trimmed == currentQuery) return
                currentQuery = trimmed
                debounceJob?.cancel()
                debounceJob = dialogScope.launch {
                    delay(350L)
                    fetchOnlinePage(reset = true)
                }
            }
        })

        binding.etOnlineModSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                debounceJob?.cancel()
                currentQuery = binding.etOnlineModSearch.text?.toString()?.trim().orEmpty()
                fetchOnlinePage(reset = true)
                true
            } else {
                false
            }
        }

        binding.btnClearOnlineSearch.setOnClickListener {
            binding.etOnlineModSearch.setText("")
            currentQuery = ""
            debounceJob?.cancel()
            fetchOnlinePage(reset = true)
        }

        binding.btnLoadMoreOnlineMods.setOnClickListener {
            fetchOnlinePage(reset = false)
        }

        binding.btnBrowseOnlineMods.setOnClickListener {
            selectTab(isOnline = true)
        }
        binding.tabOnlineMods.setOnClickListener {
            selectTab(isOnline = true)
        }
        binding.tabInstalledMods.setOnClickListener {
            selectTab(isOnline = false)
        }
        binding.btnAddModJar.setOnClickListener {
            onAddModJarClick()
        }
        binding.btnCloseMods.setOnClickListener {
            dialog.dismiss()
        }

        activeRefreshRef = WeakReference { refreshInstalledList() }
        dialog.setOnDismissListener {
            activeRefreshRef = null
            dialogScope.cancel()
            onModsChanged()
        }

        refreshInstalledList()
        selectTab(isOnline = openOnlineTabInitially)
        dialog.show()
        dialog.window?.clearFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        )
    }

    private fun isModAlreadyPresentBySlug(modsDir: File, slug: String): Boolean {
        val cleanSlug = slug.trim().lowercase(Locale.US)
        if (cleanSlug.length < 3 || !modsDir.exists()) return false
        val files = modsDir.listFiles() ?: return false
        return files.any { f ->
            if (!f.isFile) return@any false
            val name = f.name.lowercase(Locale.US)
            (name.endsWith(".jar") || name.endsWith(".jar$DISABLED_SUFFIX")) &&
                name.startsWith(cleanSlug)
        }
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.2f MB", mb)
    }

    private fun queryUriFileName(context: Context, uri: Uri): String? {
        var name: String? = null
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = cursor.getString(idx)
                }
            }
        }
        return name ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private class ModAdapter(
        private val onToggle: (ModFileItem) -> Unit,
        private val onDelete: (ModFileItem) -> Unit
    ) : ListAdapter<ModFileItem, ModAdapter.ModViewHolder>(DiffCallback) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ModViewHolder {
            val binding = ItemModBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return ModViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ModViewHolder, position: Int) {
            holder.bind(getItem(position))
        }

        inner class ModViewHolder(
            private val binding: ItemModBinding
        ) : RecyclerView.ViewHolder(binding.root) {

            fun bind(item: ModFileItem) {
                val ctx = binding.root.context
                binding.tvModName.text = item.displayName
                binding.tvModName.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (item.isEnabled) R.color.text_primary else R.color.text_secondary
                    )
                )
                val statusLabel = if (item.isEnabled) "Enabled" else "Disabled"
                binding.tvModMeta.text = "${formatFileSize(item.sizeBytes)} • $statusLabel"
                binding.tvModMeta.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (item.isEnabled) R.color.emerald_primary else R.color.text_secondary
                    )
                )

                binding.switchModEnabled.setOnCheckedChangeListener(null)
                binding.switchModEnabled.isChecked = item.isEnabled
                binding.switchModEnabled.setOnCheckedChangeListener { _, _ ->
                    onToggle(item)
                }
                binding.btnDeleteMod.setOnClickListener { onDelete(item) }
            }
        }

        companion object {
            private val DiffCallback = object : DiffUtil.ItemCallback<ModFileItem>() {
                override fun areItemsTheSame(oldItem: ModFileItem, newItem: ModFileItem): Boolean =
                    oldItem.file.absolutePath == newItem.file.absolutePath

                override fun areContentsTheSame(oldItem: ModFileItem, newItem: ModFileItem): Boolean =
                    oldItem == newItem
            }
        }
    }

    private class OnlineModAdapter(
        private val onInstallClick: (ModrinthModItem) -> Unit
    ) : ListAdapter<OnlineModRowUi, OnlineModAdapter.OnlineModViewHolder>(DiffCallback) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): OnlineModViewHolder {
            val binding = ItemOnlineModBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return OnlineModViewHolder(binding)
        }

        override fun onBindViewHolder(holder: OnlineModViewHolder, position: Int) {
            holder.bind(getItem(position))
        }

        inner class OnlineModViewHolder(
            private val binding: ItemOnlineModBinding
        ) : RecyclerView.ViewHolder(binding.root) {

            fun bind(row: OnlineModRowUi) {
                val ctx = binding.root.context
                val mod = row.mod
                binding.tvOnlineModTitle.text = mod.title
                binding.tvOnlineModMeta.text =
                    "by ${mod.author} • ${ModrinthBrowser.formatDownloadCount(mod.downloads)}"
                binding.tvOnlineModDescription.text =
                    mod.description.ifBlank { "No description provided." }

                val btn = binding.btnInstallOnlineMod
                val pct = row.downloadPercent
                when {
                    pct != null -> {
                        btn.isEnabled = false
                        btn.text = "$pct%"
                        btn.backgroundTintList = ColorStateList.valueOf(
                            ContextCompat.getColor(ctx, R.color.bg_surface)
                        )
                        btn.setTextColor(ContextCompat.getColor(ctx, R.color.emerald_primary))
                        btn.strokeWidth = 2
                        btn.strokeColor = ColorStateList.valueOf(
                            ContextCompat.getColor(ctx, R.color.bg_stroke)
                        )
                        binding.progressOnlineModDownload.visibility = View.VISIBLE
                        binding.progressOnlineModDownload.progress = pct
                    }
                    row.isInstalled -> {
                        btn.isEnabled = true
                        btn.text = ctx.getString(R.string.btn_mod_installed)
                        btn.backgroundTintList = ColorStateList.valueOf(
                            ContextCompat.getColor(ctx, R.color.emerald_tint)
                        )
                        btn.setTextColor(ContextCompat.getColor(ctx, R.color.emerald_primary))
                        btn.strokeWidth = 2
                        btn.strokeColor = ColorStateList.valueOf(
                            ContextCompat.getColor(ctx, R.color.emerald_stroke)
                        )
                        binding.progressOnlineModDownload.visibility = View.GONE
                    }
                    else -> {
                        btn.isEnabled = true
                        btn.text = ctx.getString(R.string.btn_install_mod)
                        btn.backgroundTintList = ColorStateList.valueOf(
                            ContextCompat.getColor(ctx, R.color.emerald_primary)
                        )
                        btn.setTextColor(ContextCompat.getColor(ctx, R.color.text_on_emerald))
                        btn.strokeWidth = 0
                        binding.progressOnlineModDownload.visibility = View.GONE
                    }
                }
                btn.setOnClickListener { onInstallClick(mod) }
            }
        }

        companion object {
            private val DiffCallback = object : DiffUtil.ItemCallback<OnlineModRowUi>() {
                override fun areItemsTheSame(
                    oldItem: OnlineModRowUi,
                    newItem: OnlineModRowUi
                ): Boolean = oldItem.mod.projectId == newItem.mod.projectId

                override fun areContentsTheSame(
                    oldItem: OnlineModRowUi,
                    newItem: OnlineModRowUi
                ): Boolean = oldItem == newItem
            }
        }
    }
}
