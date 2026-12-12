package com.example.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.R
import com.example.databinding.DialogOfflineSkinBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Lightweight, zero-mod Offline Skin Changer for kngoLauncher.
 * - Stores the active offline skin PNG at `filesDir/skins/custom_offline_skin.png`.
 * - Generates `<minecraftDir>/resourcepacks/kngo_skin_pack.zip` covering legacy + modern
 *   wide/slim Steve & Alex texture paths.
 * - Safely appends/removes `"file/kngo_skin_pack.zip"` inside `<minecraftDir>/options.txt`
 *   without touching other packs, keybinds, or audio sliders.
 */
object OfflineSkinManager {

    const val CUSTOM_SKIN_REL_PATH = "skins/custom_offline_skin.png"
    const val SKIN_PACK_ZIP_NAME = "kngo_skin_pack.zip"
    const val SKIN_PACK_OPTIONS_ENTRY = "\"file/kngo_skin_pack.zip\""
    const val PACK_MCMETA_CONTENT =
        """{"pack":{"pack_format":15,"description":"kngoLauncher Offline Skin"}}"""

    val SKIN_ZIP_TEXTURE_PATHS = listOf(
        "assets/minecraft/textures/entity/steve.png",
        "assets/minecraft/textures/entity/alex.png",
        "assets/minecraft/textures/entity/player/wide/steve.png",
        "assets/minecraft/textures/entity/player/slim/alex.png"
    )

    private const val COLOR_TEXT_SECONDARY = 0xFF9BA1A6.toInt()
    private const val COLOR_EMERALD = 0xFF1BD96A.toInt()
    private const val COLOR_DANGER = 0xFFEF4444.toInt()
    private const val TIMEOUT_MS = 8_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_SKIN_BYTES = 512 * 1024
    private val VALID_USERNAME_REGEX = Regex("^[A-Za-z0-9_]{3,16}$")

    private var activeDialogBindingRef: WeakReference<DialogOfflineSkinBinding>? = null
    private var activeDialogContextRef: WeakReference<Context>? = null

    fun skinFile(context: Context): File = File(context.filesDir, CUSTOM_SKIN_REL_PATH)

    fun hasCustomSkin(context: Context): Boolean {
        val file = skinFile(context)
        return file.exists() && file.length() > 0L
    }

    fun isValidMinecraftUsername(username: String): Boolean =
        VALID_USERNAME_REGEX.matches(username.trim())

    fun showDialog(
        activity: AppCompatActivity,
        initialUsername: String?,
        selectedVersionId: String?,
        onSelectPngFile: () -> Unit,
        onSkinChanged: (skinPath: String?) -> Unit = {}
    ) {
        val binding = DialogOfflineSkinBinding.inflate(LayoutInflater.from(activity))
        activeDialogBindingRef = WeakReference(binding)
        activeDialogContextRef = WeakReference(activity)

        val cleanInitial = initialUsername?.trim().orEmpty()
        if (isValidMinecraftUsername(cleanInitial)) {
            binding.etSkinUsername.setText(cleanInitial)
        }

        refreshHeadPreview(activity, binding)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.offline_skin_dialog_title))
            .setView(binding.root)
            .setNegativeButton("Close") { dlg, _ -> dlg.dismiss() }
            .create()

        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(COLOR_TEXT_SECONDARY)
        }
        dialog.setOnDismissListener {
            activeDialogBindingRef = null
            activeDialogContextRef = null
        }

        binding.btnFetchSkin.setOnClickListener {
            val username = binding.etSkinUsername.text?.toString()?.trim().orEmpty()
            if (!isValidMinecraftUsername(username)) {
                showFeedback(
                    binding,
                    "Username must be 3–16 letters, numbers, or underscores.",
                    isError = true
                )
                return@setOnClickListener
            }

            setFetchBusy(binding, busy = true)
            showFeedback(binding, "Fetching skin for $username...", isError = false)

            activity.lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = downloadSkinBytesFromMinotar(username)
                        validateSkinDimensions(bytes)
                        saveSkinAndApplyToInstances(activity, bytes, selectedVersionId)
                    }
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                setFetchBusy(binding, busy = false)

                result.onSuccess { savedFile ->
                    refreshHeadPreview(activity, binding)
                    showFeedback(binding, "Applied Java skin for '$username'.", isError = false)
                    onSkinChanged(savedFile.absolutePath)
                    Toast.makeText(activity, "Offline skin updated ($username)", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    showFeedback(
                        binding,
                        err.message ?: "Unable to fetch skin from Minotar.",
                        isError = true
                    )
                }
            }
        }

        binding.btnSelectSkinPng.setOnClickListener {
            onSelectPngFile()
        }

        binding.btnResetSkin.setOnClickListener {
            activity.lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    resetCustomSkin(activity, selectedVersionId)
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                refreshHeadPreview(activity, binding)
                showFeedback(binding, "Restored default Steve skin.", isError = false)
                onSkinChanged(null)
                Toast.makeText(activity, "Skin reset to default Steve", Toast.LENGTH_SHORT).show()
            }
        }

        dialog.show()
    }

    /**
     * Handles a PNG file selected via `ActivityResultContracts.OpenDocument()`, validating
     * dimensions (`64x64` or `64x32`) with `BitmapFactory.Options(inJustDecodeBounds = true)`
     * before accepting and generating `kngo_skin_pack.zip`.
     */
    fun handlePickedSkinUri(
        activity: AppCompatActivity,
        uri: Uri,
        selectedVersionId: String?,
        onSkinChanged: (skinPath: String?) -> Unit = {}
    ) {
        val activeBinding = activeDialogBindingRef?.get()
        if (activeBinding != null) {
            setFetchBusy(activeBinding, busy = true)
            showFeedback(activeBinding, "Validating selected PNG...", isError = false)
        }

        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val (width, height) = decodePngBoundsFromUri(activity, uri)
                    if (width != 64 || (height != 64 && height != 32)) {
                        throw IOException(
                            "Invalid skin dimensions (${width}x${height}). Must be strictly 64x64 or 64x32 PNG."
                        )
                    }
                    val bytes = readBoundedBytesFromUri(activity, uri)
                    saveSkinAndApplyToInstances(activity, bytes, selectedVersionId)
                }
            }

            if (activity.isFinishing || activity.isDestroyed) return@launch
            activeBinding?.let { setFetchBusy(it, busy = false) }

            result.onSuccess { savedFile ->
                activeBinding?.let { binding ->
                    refreshHeadPreview(activity, binding)
                    showFeedback(binding, "Custom local PNG skin applied!", isError = false)
                }
                onSkinChanged(savedFile.absolutePath)
                Toast.makeText(activity, "Custom offline skin applied!", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                val msg = err.message ?: "Failed to load selected PNG skin."
                activeBinding?.let { showFeedback(it, msg, isError = true) }
                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun refreshHeadPreview(context: Context, binding: DialogOfflineSkinBinding) {
        val file = skinFile(context)
        if (!file.exists() || file.length() <= 0L) {
            binding.ivSkinHeadPreview.setImageResource(R.drawable.ic_skin_head)
            binding.tvSkinPreviewStatus.text = "Default Steve (Built-in)"
            return
        }

        val headBitmap = extractCrispHeadBitmap(file)
        if (headBitmap != null) {
            binding.ivSkinHeadPreview.setImageBitmap(headBitmap)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            binding.tvSkinPreviewStatus.text = "Custom Skin (${opts.outWidth}x${opts.outHeight} PNG)"
        } else {
            binding.ivSkinHeadPreview.setImageResource(R.drawable.ic_skin_head)
            binding.tvSkinPreviewStatus.text = "Default Steve (Built-in)"
        }
    }

    /**
     * Extracts `(8, 8, 8, 8)` head and `(40, 8, 8, 8)` hat overlay directly from
     * `custom_offline_skin.png` and scales 64x64 using nearest-neighbor (`filter = false`).
     */
    fun extractCrispHeadBitmap(skinPngFile: File): Bitmap? {
        if (!skinPngFile.exists() || skinPngFile.length() <= 0L) return null
        val sourceOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val source = BitmapFactory.decodeFile(skinPngFile.absolutePath, sourceOpts) ?: return null
        var head: Bitmap? = null
        var hat: Bitmap? = null
        var composite8: Bitmap? = null
        return try {
            if (source.width < 64 || source.height < 32) return null
            head = Bitmap.createBitmap(source, 8, 8, 8, 8)
            hat = Bitmap.createBitmap(source, 40, 8, 8, 8)
            composite8 = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(composite8)
            val paint = Paint().apply {
                isFilterBitmap = false
                isAntiAlias = false
            }
            canvas.drawBitmap(head, 0f, 0f, paint)
            canvas.drawBitmap(hat, 0f, 0f, paint)
            Bitmap.createScaledBitmap(composite8, 64, 64, false)
        } catch (_: Throwable) {
            null
        } finally {
            composite8?.recycle()
            hat?.recycle()
            head?.recycle()
            source.recycle()
        }
    }

    fun prepareSkinPackForLaunch(
        context: Context,
        minecraftDir: File,
        isOfflineAccount: Boolean
    ) {
        val customSkin = skinFile(context)
        if (isOfflineAccount && customSkin.exists() && customSkin.length() > 0L) {
            generateSkinResourcePack(minecraftDir, customSkin)
            syncResourcePackInOptionsTxt(minecraftDir, enableSkinPack = true)
        } else {
            removeSkinResourcePackAndOptions(minecraftDir)
        }
    }

    fun saveSkinAndApplyToInstances(
        context: Context,
        pngBytes: ByteArray,
        selectedVersionId: String?
    ): File {
        val target = skinFile(context)
        target.parentFile?.mkdirs()
        target.writeBytes(pngBytes)

        PotatoModeManager.resolveTargetMinecraftDirs(context, selectedVersionId).forEach { mcDir ->
            generateSkinResourcePack(mcDir, target)
            syncResourcePackInOptionsTxt(mcDir, enableSkinPack = true)
        }
        return target
    }

    fun resetCustomSkin(context: Context, selectedVersionId: String?) {
        val target = skinFile(context)
        if (target.exists()) target.delete()
        PotatoModeManager.resolveTargetMinecraftDirs(context, selectedVersionId).forEach { mcDir ->
            removeSkinResourcePackAndOptions(mcDir)
        }
    }

    fun removeSkinResourcePackAndOptions(minecraftDir: File) {
        val packFile = File(minecraftDir, "resourcepacks/$SKIN_PACK_ZIP_NAME")
        if (packFile.exists()) {
            packFile.delete()
        }
        if (File(minecraftDir, "options.txt").exists()) {
            syncResourcePackInOptionsTxt(minecraftDir, enableSkinPack = false)
        }
    }

    /**
     * Generates `<minecraftDir>/resourcepacks/kngo_skin_pack.zip` with `pack.mcmeta` and
     * all wide/slim legacy + modern player texture paths.
     */
    fun generateSkinResourcePack(minecraftDir: File, skinPngFile: File): File {
        if (!skinPngFile.exists() || skinPngFile.length() <= 0L) {
            throw IOException("Custom skin PNG not found: ${skinPngFile.absolutePath}")
        }
        val packsDir = File(minecraftDir, "resourcepacks").apply { mkdirs() }
        val zipFile = File(packsDir, SKIN_PACK_ZIP_NAME)
        val tmpFile = File(packsDir, "$SKIN_PACK_ZIP_NAME.tmp")
        val skinBytes = skinPngFile.readBytes()
        val metaBytes = PACK_MCMETA_CONTENT.toByteArray(Charsets.UTF_8)

        ZipOutputStream(FileOutputStream(tmpFile)).use { zos ->
            zos.putNextEntry(ZipEntry("pack.mcmeta"))
            zos.write(metaBytes)
            zos.closeEntry()

            SKIN_ZIP_TEXTURE_PATHS.forEach { entryPath ->
                zos.putNextEntry(ZipEntry(entryPath))
                zos.write(skinBytes)
                zos.closeEntry()
            }
        }

        if (zipFile.exists()) zipFile.delete()
        if (!tmpFile.renameTo(zipFile)) {
            tmpFile.copyTo(zipFile, overwrite = true)
            tmpFile.delete()
        }
        return zipFile
    }

    /**
     * Appends or removes `"file/kngo_skin_pack.zip"` inside `<minecraftDir>/options.txt`'s
     * `resourcePacks:[...]` array without disturbing `"vanilla"`, other packs, keybinds, or audio.
     */
    fun syncResourcePackInOptionsTxt(minecraftDir: File, enableSkinPack: Boolean): File {
        if (!minecraftDir.exists()) {
            minecraftDir.mkdirs()
        }
        val optionsFile = File(minecraftDir, "options.txt")
        val existingLines = if (optionsFile.exists()) {
            runCatching { optionsFile.readLines() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        var foundResourcePacksLine = false
        val updatedLines = ArrayList<String>(existingLines.size + 1)

        for (rawLine in existingLines) {
            if (rawLine.isBlank()) continue
            val colonIdx = rawLine.indexOf(':')
            if (colonIdx <= 0) {
                updatedLines.add(rawLine)
                continue
            }
            val key = rawLine.substring(0, colonIdx).trim()
            if (key == "resourcePacks") {
                if (!foundResourcePacksLine) {
                    foundResourcePacksLine = true
                    val rawValue = rawLine.substring(colonIdx + 1).trim()
                    val updatedArray = updateResourcePacksArrayValue(rawValue, enableSkinPack)
                    updatedLines.add("resourcePacks:$updatedArray")
                }
            } else {
                updatedLines.add(rawLine)
            }
        }

        if (!foundResourcePacksLine && enableSkinPack) {
            updatedLines.add("resourcePacks:[\"vanilla\",$SKIN_PACK_OPTIONS_ENTRY]")
        }

        val content = if (updatedLines.isEmpty()) {
            ""
        } else {
            updatedLines.joinToString(separator = "\n", postfix = "\n")
        }
        optionsFile.writeText(content)
        return optionsFile
    }

    fun updateResourcePacksArrayValue(rawArrayValue: String, enableSkinPack: Boolean): String {
        val inner = rawArrayValue.trim()
            .removePrefix("[")
            .removeSuffix("]")
            .trim()
        val entries = if (inner.isBlank()) {
            mutableListOf()
        } else {
            inner.split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableList()
        }

        val normalizedPackTarget = SKIN_PACK_OPTIONS_ENTRY.lowercase()
        entries.removeAll { it.lowercase() == normalizedPackTarget || it.lowercase() == "\"kngo_skin_pack.zip\"" }

        if (enableSkinPack) {
            if (entries.none { it.equals("\"vanilla\"", ignoreCase = true) }) {
                entries.add(0, "\"vanilla\"")
            }
            entries.add(SKIN_PACK_OPTIONS_ENTRY)
        }

        return entries.joinToString(prefix = "[", separator = ",", postfix = "]")
    }

    private fun downloadSkinBytesFromMinotar(username: String): ByteArray {
        var currentUrl = "https://minotar.net/skin/$username"
        var activeConn: HttpURLConnection? = null
        try {
            for (hop in 0..MAX_REDIRECTS) {
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    useCaches = false
                    setRequestProperty("User-Agent", "kngoLauncher-Android")
                }
                activeConn = conn

                val code = conn.responseCode
                if (code in setOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location")?.trim().orEmpty()
                    conn.disconnect()
                    activeConn = null
                    if (location.isBlank()) {
                        throw IOException("Empty redirect Location from Minotar")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }

                if (code !in 200..299) {
                    throw IOException("Minotar returned HTTP $code for '$username'")
                }

                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                conn.inputStream.use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (out.size() + read > MAX_SKIN_BYTES) {
                            throw IOException("Downloaded skin exceeds 512KB limit")
                        }
                        out.write(buffer, 0, read)
                    }
                }
                return out.toByteArray()
            }
            throw IOException("Too many HTTP redirects fetching skin")
        } finally {
            activeConn?.disconnect()
        }
    }

    private fun validateSkinDimensions(pngBytes: ByteArray) {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, opts)
        if (opts.outWidth != 64 || (opts.outHeight != 64 && opts.outHeight != 32)) {
            throw IOException(
                "Invalid skin dimensions (${opts.outWidth}x${opts.outHeight}). Expected 64x64 or 64x32 PNG."
            )
        }
    }

    private fun decodePngBoundsFromUri(context: Context, uri: Uri): Pair<Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to read selected file.")
        stream.use { input ->
            BitmapFactory.decodeStream(input, null, opts)
        }
        return opts.outWidth to opts.outHeight
    }

    private fun readBoundedBytesFromUri(context: Context, uri: Uri): ByteArray {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open selected PNG file.")
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        stream.use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                if (out.size() + read > MAX_SKIN_BYTES) {
                    throw IOException("Skin PNG file is too large (max 512KB).")
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun setFetchBusy(binding: DialogOfflineSkinBinding, busy: Boolean) {
        binding.progressSkinFetch.visibility = if (busy) View.VISIBLE else View.GONE
        binding.btnFetchSkin.isEnabled = !busy
        binding.btnSelectSkinPng.isEnabled = !busy
        binding.btnResetSkin.isEnabled = !busy
    }

    private fun showFeedback(binding: DialogOfflineSkinBinding, message: String, isError: Boolean) {
        binding.tvSkinActionFeedback.visibility = View.VISIBLE
        binding.tvSkinActionFeedback.text = message
        binding.tvSkinActionFeedback.setTextColor(if (isError) COLOR_DANGER else COLOR_EMERALD)
    }
}
