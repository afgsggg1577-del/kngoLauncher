package com.example.engine

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.ErrorCode
import com.example.ErrorDialogManager
import com.example.R
import com.example.data.model.JvmRuntime
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Offline / manual JRE archive installer supporting streaming extraction of `.tar.xz`
 * (via Apache Commons Compress `XZCompressorInputStream` + `TarArchiveInputStream`) and
 * `.zip` (via `ZipInputStream`) without loading archives into memory.
 */
object ManualJavaInstaller {

    const val GITHUB_OPENJDK_RELEASES_URL =
        "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases"

    private const val COLOR_TEXT_PRIMARY = 0xFFF1F3F5.toInt()
    private const val COLOR_TEXT_SECONDARY = 0xFF9BA1A6.toInt()
    private const val COLOR_EMERALD = 0xFF1BD96A.toInt()
    private const val COLOR_TRACK = 0xFF2A2E35.toInt()
    private const val BUFFER_SIZE = 16 * 1024

    enum class ArchiveFormat {
        TAR_XZ,
        ZIP
    }

    fun showInstallDialog(
        context: Context,
        onSelectJreFile: () -> Unit
    ) {
        val padPx = dp(context, 20f)
        val smallTopPx = dp(context, 12f)

        val bodyView = TextView(context).apply {
            text = context.getString(R.string.manual_java_dialog_body)
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(0f, 1.25f)
        }

        val footerView = TextView(context).apply {
            text = context.getString(R.string.manual_java_dialog_footer)
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.ITALIC)
            setPadding(0, smallTopPx, 0, 0)
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padPx, dp(context, 10f), padPx, dp(context, 4f))
            addView(bodyView)
            addView(footerView)
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.manual_java_title))
            .setView(container)
            .setPositiveButton(context.getString(R.string.manual_java_btn_select)) { dlg, _ ->
                dlg.dismiss()
                onSelectJreFile()
            }
            .setNeutralButton(context.getString(R.string.manual_java_btn_download)) { _, _ ->
                openGitHubReleasesSafely(context)
            }
            .setNegativeButton(context.getString(R.string.btn_cancel)) { dlg, _ ->
                dlg.dismiss()
            }
            .create()

        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(COLOR_EMERALD)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(COLOR_TEXT_PRIMARY)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(COLOR_TEXT_SECONDARY)
        }
        dialog.show()
    }

    private fun openGitHubReleasesSafely(context: Context) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_OPENJDK_RELEASES_URL))
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                context,
                "No browser app installed to open GitHub Releases",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun installFromUri(
        activity: AppCompatActivity,
        uri: Uri,
        onInstalled: (JvmRuntime) -> Unit = {}
    ) {
        val (displayName, fileSizeBytes) = queryUriMetadata(activity, uri)
        val runtimeManager = JavaRuntimeManager(activity.applicationContext)
        val is32Bit = runtimeManager.is32BitDevice()

        val progressUi = createProgressDialog(activity, displayName ?: "JRE archive")
        progressUi.dialog.show()

        activity.lifecycleScope.launch {
            var lastUiUpdateMs = 0L
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = activity.contentResolver.openInputStream(uri)
                        ?: throw IOException("Unable to open selected file stream: $uri")
                    stream.use { input ->
                        extractAndInstallFromStream(
                            filesDir = activity.applicationContext.filesDir,
                            inputStream = input,
                            fileName = displayName ?: uri.lastPathSegment,
                            totalBytes = fileSizeBytes,
                            is32BitDevice = is32Bit,
                            onProgress = { readBytes, total ->
                                val now = System.currentTimeMillis()
                                if (now - lastUiUpdateMs >= 80L || (total > 0L && readBytes >= total)) {
                                    lastUiUpdateMs = now
                                    activity.runOnUiThread {
                                        if (!activity.isFinishing && !activity.isDestroyed) {
                                            updateProgressDialog(progressUi, readBytes, total)
                                        }
                                    }
                                }
                            }
                        )
                    }
                }
            }

            if (!activity.isFinishing && !activity.isDestroyed && progressUi.dialog.isShowing) {
                progressUi.dialog.dismiss()
            }

            result.onSuccess { installedRuntime ->
                Toast.makeText(
                    activity,
                    "JRE ${installedRuntime.majorVersion} installed and configured successfully!",
                    Toast.LENGTH_LONG
                ).show()
                onInstalled(installedRuntime)
            }.onFailure { err ->
                val msg = buildString {
                    appendLine("Failed to manually install JRE archive${if (!displayName.isNullOrBlank()) " ($displayName)" else ""}.")
                    appendLine("Reason: ${err.message ?: err::class.java.simpleName}")
                }
                ErrorDialogManager.showError(
                    context = activity,
                    errorCode = ErrorCode.ERR_201,
                    title = "Manual Java Installation Failed",
                    throwableOrMessage = msg
                )
            }
        }
    }

    /**
     * Streams an archive from [inputStream] into `<filesDir>/runtimes/staging/`, detects
     * the Java major version (`8`, `17`, or `21`), moves it into `<filesDir>/runtimes/jre-<majorVersion>/`,
     * validates `bin/java` and `libjvm.so`, and sets executable permissions.
     * Always cleans up `staging/` in `finally`.
     */
    fun extractAndInstallFromStream(
        filesDir: File,
        inputStream: InputStream,
        fileName: String?,
        totalBytes: Long = -1L,
        is32BitDevice: Boolean = false,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): JvmRuntime {
        val runtimesDir = File(filesDir, "runtimes").apply { mkdirs() }
        val stagingDir = File(runtimesDir, "staging")
        cleanDirectory(stagingDir)
        stagingDir.mkdirs()

        try {
            val countingStream = CountingInputStream(inputStream) { bytesRead ->
                onProgress(bytesRead, totalBytes)
            }
            val buffered = BufferedInputStream(countingStream, 32 * 1024)
            val format = detectArchiveFormat(buffered, fileName)

            when (format) {
                ArchiveFormat.TAR_XZ -> {
                    XZCompressorInputStream(buffered).use { xzIn ->
                        extractTarStream(xzIn, stagingDir)
                    }
                }
                ArchiveFormat.ZIP -> {
                    extractZipStream(buffered, stagingDir)
                }
            }

            val jreRoot = resolveExtractedJreRoot(stagingDir)
            val majorVersion = detectJavaMajorVersion(jreRoot, fileName)
                ?: throw IOException(
                    "Could not auto-detect Java version (JRE 8, 17, or 21) from 'release' file or archive name '${fileName.orEmpty()}'."
                )

            if (is32BitDevice && majorVersion != 8) {
                throw IOException(
                    "32-bit CPU detected: JRE $majorVersion is incompatible with 32-bit Android. Please install a 32-bit JRE 8 archive."
                )
            }

            val targetRuntime = when (majorVersion) {
                8 -> JvmRuntime.JAVA_8
                17 -> JvmRuntime.JAVA_17
                21 -> JvmRuntime.JAVA_21
                else -> throw IOException("Unsupported Java major version: JRE $majorVersion")
            }

            val targetDir = File(runtimesDir, targetRuntime.directoryName)
            cleanDirectory(targetDir)
            moveDirectoryContents(jreRoot, targetDir)

            if (!verifyExtractedRuntime(targetDir)) {
                cleanDirectory(targetDir)
                throw IOException(
                    "Extracted JRE $majorVersion is incomplete or corrupted: missing bin/java or libjvm.so inside ${targetDir.absolutePath}."
                )
            }

            applyExecutablePermissions(targetDir)
            return targetRuntime
        } finally {
            cleanDirectory(stagingDir)
        }
    }

    fun detectArchiveFormat(bufferedStream: BufferedInputStream, fileName: String?): ArchiveFormat {
        bufferedStream.mark(16)
        val header = ByteArray(6)
        val read = bufferedStream.read(header)
        bufferedStream.reset()

        if (read >= 6 &&
            header[0] == 0xFD.toByte() &&
            header[1] == 0x37.toByte() &&
            header[2] == 0x7A.toByte() &&
            header[3] == 0x58.toByte() &&
            header[4] == 0x5A.toByte() &&
            header[5] == 0x00.toByte()
        ) {
            return ArchiveFormat.TAR_XZ
        }
        if (read >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            (header[2] == 0x03.toByte() || header[2] == 0x05.toByte())
        ) {
            return ArchiveFormat.ZIP
        }

        val lower = fileName.orEmpty().lowercase()
        return when {
            lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> ArchiveFormat.TAR_XZ
            lower.endsWith(".zip") -> ArchiveFormat.ZIP
            else -> throw IOException(
                "Unsupported file format (${fileName ?: "unknown"}). Please select a .tar.xz or .zip JRE archive."
            )
        }
    }

    fun detectJavaMajorVersion(jreRoot: File, archiveFileName: String?): Int? {
        val releaseCandidates = listOf(
            File(jreRoot, "release"),
            File(jreRoot, "jre/release")
        )
        for (releaseFile in releaseCandidates) {
            if (releaseFile.exists() && releaseFile.isFile) {
                val parsed = parseMajorFromReleaseText(releaseFile.readText())
                if (parsed != null) return parsed
            }
        }
        return parseMajorFromArchiveName(archiveFileName)
    }

    fun parseMajorFromReleaseText(releaseText: String): Int? {
        val match = Regex("""JAVA_VERSION\s*=\s*"([^"]+)"""").find(releaseText) ?: return null
        val version = match.groupValues[1].trim()
        return when {
            version.startsWith("1.8") || version.startsWith("8.") || version == "8" -> 8
            version.startsWith("17.") || version == "17" || version.startsWith("16.") -> 17
            version.startsWith("21.") || version == "21" -> 21
            else -> {
                val major = version.substringBefore('.').toIntOrNull() ?: return null
                when {
                    major >= 21 -> 21
                    major >= 16 -> 17
                    major == 8 -> 8
                    else -> null
                }
            }
        }
    }

    fun parseMajorFromArchiveName(fileName: String?): Int? {
        val lower = fileName.orEmpty().lowercase()
        if (lower.isBlank()) return null
        return when {
            Regex("""(?:jre|jdk|java|openjdk)[-_.]?21\b""").containsMatchIn(lower) ||
                lower.contains("-21.") || lower.contains("_21.") -> 21
            Regex("""(?:jre|jdk|java|openjdk)[-_.]?17\b""").containsMatchIn(lower) ||
                lower.contains("-17.") || lower.contains("_17.") -> 17
            Regex("""(?:jre|jdk|java|openjdk)[-_.]?8\b""").containsMatchIn(lower) ||
                lower.contains("1.8.") || lower.contains("-8u") -> 8
            else -> null
        }
    }

    fun verifyExtractedRuntime(targetDir: File): Boolean {
        if (!targetDir.exists() || !targetDir.isDirectory) return false
        val hasJavaBin = File(targetDir, "bin/java").isFile || File(targetDir, "jre/bin/java").isFile
        val hasLibJvm = targetDir.walkTopDown()
            .maxDepth(5)
            .any { it.isFile && it.name == "libjvm.so" }
        return hasJavaBin && hasLibJvm
    }

    private fun resolveExtractedJreRoot(stagingDir: File): File {
        if (hasRuntimeMarker(stagingDir)) return stagingDir

        val topDirs = stagingDir.listFiles()?.filter { it.isDirectory }.orEmpty()
        for (dir in topDirs) {
            if (hasRuntimeMarker(dir)) return dir
        }
        for (dir in topDirs) {
            val nested = dir.listFiles()?.filter { it.isDirectory }.orEmpty()
            for (sub in nested) {
                if (hasRuntimeMarker(sub)) return sub
            }
        }
        return stagingDir
    }

    private fun hasRuntimeMarker(dir: File): Boolean =
        File(dir, "release").isFile ||
            File(dir, "bin/java").isFile ||
            File(dir, "jre/bin/java").isFile

    private fun extractTarStream(input: InputStream, targetDir: File) {
        val canonicalRoot = targetDir.canonicalPath
        val canonicalPrefix = if (canonicalRoot.endsWith(File.separator)) {
            canonicalRoot
        } else {
            canonicalRoot + File.separator
        }
        val buffer = ByteArray(BUFFER_SIZE)

        TarArchiveInputStream(input).use { tais ->
            while (true) {
                val entry = tais.nextEntry ?: break
                val cleanName = entry.name.removePrefix("./").trimStart('/')
                if (cleanName.isBlank() || cleanName == ".") continue

                val outFile = File(targetDir, cleanName)
                val outCanonical = outFile.canonicalPath
                if (outCanonical != canonicalRoot && !outCanonical.startsWith(canonicalPrefix)) {
                    throw SecurityException("Blocked tar path traversal: ${entry.name}")
                }

                when {
                    entry.isDirectory -> outFile.mkdirs()
                    entry.isSymbolicLink -> {
                        if (entry.linkName.isNotBlank()) {
                            outFile.parentFile?.mkdirs()
                            if (outFile.exists()) outFile.delete()
                            runCatching { Os.symlink(entry.linkName, outFile.absolutePath) }
                        }
                    }
                    else -> {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                val read = tais.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                            }
                        }
                        if ((entry.mode and 0b001_000_000) != 0) {
                            markExecutable(outFile)
                        }
                    }
                }
            }
        }
    }

    private fun extractZipStream(input: InputStream, targetDir: File) {
        val canonicalRoot = targetDir.canonicalPath
        val canonicalPrefix = if (canonicalRoot.endsWith(File.separator)) {
            canonicalRoot
        } else {
            canonicalRoot + File.separator
        }
        val buffer = ByteArray(BUFFER_SIZE)

        ZipInputStream(input).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val cleanName = entry.name.replace('\\', '/').removePrefix("./").trimStart('/')
                if (cleanName.isBlank() || cleanName == ".") {
                    zis.closeEntry()
                    continue
                }
                val outFile = File(targetDir, cleanName)
                val outCanonical = outFile.canonicalPath
                if (outCanonical != canonicalRoot && !outCanonical.startsWith(canonicalPrefix)) {
                    throw SecurityException("Blocked zip path traversal: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { out ->
                        while (true) {
                            val read = zis.read(buffer)
                            if (read == -1) break
                            out.write(buffer, 0, read)
                        }
                    }
                }
                zis.closeEntry()
            }
        }
    }

    private fun moveDirectoryContents(sourceDir: File, targetDir: File) {
        if (sourceDir.renameTo(targetDir)) return
        targetDir.mkdirs()
        val buffer = ByteArray(BUFFER_SIZE)
        sourceDir.listFiles()?.forEach { child ->
            val dest = File(targetDir, child.name)
            if (child.isDirectory) {
                moveDirectoryContents(child, dest)
            } else {
                dest.parentFile?.mkdirs()
                if (!child.renameTo(dest)) {
                    child.inputStream().use { inStream ->
                        FileOutputStream(dest).use { outStream ->
                            while (true) {
                                val read = inStream.read(buffer)
                                if (read == -1) break
                                outStream.write(buffer, 0, read)
                            }
                        }
                    }
                    child.delete()
                }
            }
        }
    }

    private fun applyExecutablePermissions(rootDir: File) {
        rootDir.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            val path = file.absolutePath.replace('\\', '/')
            if (path.contains("/bin/") || file.name.endsWith(".so") || file.name == "java") {
                markExecutable(file)
            }
        }
    }

    private fun markExecutable(file: File) {
        runCatching { file.setExecutable(true, false) }
        runCatching { Os.chmod(file.absolutePath, 0b111_101_101) }
    }

    private fun cleanDirectory(dir: File) {
        if (dir.exists()) {
            dir.deleteRecursively()
        }
    }

    private fun queryUriMetadata(context: Context, uri: Uri): Pair<String?, Long> {
        var displayName: String? = null
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        return displayName to size
    }

    private data class ProgressDialogUi(
        val dialog: AlertDialog,
        val progressBar: ProgressBar,
        val statusText: TextView,
        val fileName: String
    )

    private fun createProgressDialog(context: Context, fileName: String): ProgressDialogUi {
        val padPx = dp(context, 20f)
        val statusText = TextView(context).apply {
            text = "Extracting $fileName..."
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        val progressBar = ProgressBar(
            context,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            isIndeterminate = true
            max = 100
            progressTintList = ColorStateList.valueOf(COLOR_EMERALD)
            progressBackgroundTintList = ColorStateList.valueOf(COLOR_TRACK)
            indeterminateTintList = ColorStateList.valueOf(COLOR_EMERALD)
            setPadding(0, dp(context, 12f), 0, 0)
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padPx, dp(context, 12f), padPx, padPx)
            addView(statusText)
            addView(progressBar)
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Installing Java Runtime")
            .setView(container)
            .setCancelable(false)
            .create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)
        return ProgressDialogUi(dialog, progressBar, statusText, fileName)
    }

    private fun updateProgressDialog(ui: ProgressDialogUi, readBytes: Long, totalBytes: Long) {
        val readMb = readBytes / (1024f * 1024f)
        if (totalBytes > 0L) {
            val pct = ((readBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            val totalMb = totalBytes / (1024f * 1024f)
            ui.progressBar.isIndeterminate = false
            ui.progressBar.progress = pct
            ui.statusText.text = String.format(
                "Extracting %s (%d%% • %.1f / %.1f MB)",
                ui.fileName,
                pct,
                readMb,
                totalMb
            )
        } else {
            ui.progressBar.isIndeterminate = true
            ui.statusText.text = String.format(
                "Extracting %s (%.1f MB read)...",
                ui.fileName,
                readMb
            )
        }
    }

    private fun dp(context: Context, value: Float): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics
        ).toInt()

    private class CountingInputStream(
        input: InputStream,
        private val onBytesRead: (Long) -> Unit
    ) : FilterInputStream(input) {
        private var count = 0L

        override fun read(): Int {
            val b = super.read()
            if (b != -1) {
                count++
                onBytesRead(count)
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                count += n
                onBytesRead(count)
            }
            return n
        }
    }
}
