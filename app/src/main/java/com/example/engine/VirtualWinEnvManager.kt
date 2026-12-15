package com.example.engine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import com.example.ErrorCode
import com.example.LauncherModuleException
import com.example.data.model.DownloadProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

data class VirtualWinEnvStatus(
    val isReady: Boolean,
    val abiFolder: String,
    val isSupportedAbi: Boolean,
    val requiresBox64: Boolean,
    val rootDir: File,
    val wineBinary: File?,
    val box64Binary: File?,
    val windowsJavaExe: File?,
    val winePrefixDir: File,
    val missingComponents: List<String>,
    val summaryLabel: String
) {
    fun formatReport(): String = buildString {
        appendLine("CPU Architecture: $abiFolder (Supported: $isSupportedAbi, Box64 Required: $requiresBox64)")
        appendLine("Virtual Env Root: ${rootDir.absolutePath}")
        appendLine("WINEPREFIX: ${winePrefixDir.absolutePath}")
        appendLine("Wine Binary: ${wineBinary?.absolutePath ?: "MISSING"}")
        if (requiresBox64) {
            appendLine("Box64 Binary: ${box64Binary?.absolutePath ?: "MISSING"}")
        }
        appendLine("Windows Java (javaw.exe): ${windowsJavaExe?.absolutePath ?: "MISSING"}")
        if (missingComponents.isNotEmpty()) {
            appendLine()
            appendLine("Missing Components:")
            missingComponents.forEach { appendLine(" • $it") }
        }
    }
}

/**
 * Manages the on-demand **Virtual Windows Environment (MojoLauncher Style)** inside
 * `context.filesDir/virtual_win_env/` without bundling heavy Wine/Box64 payloads into the APK.
 */
class VirtualWinEnvManager(private val context: Context) {

    fun rootDir(): File = File(context.filesDir, DIR_VIRTUAL_WIN_ENV)

    fun winePrefixDir(): File = File(rootDir(), "prefix")

    fun downloadsCacheDir(): File = File(context.filesDir, "virtual_env_cache").apply { mkdirs() }

    fun inspectStatus(rawAbi: String = RuntimeUrls.detectPrimaryAbi()): VirtualWinEnvStatus {
        val abiFolder = RuntimeUrls.normalizeAbiFolder(rawAbi)
        val isSupported = RuntimeUrls.isVirtualWinSupportedAbi(abiFolder)
        val requiresBox64 = abiFolder == "arm64-v8a"
        val root = rootDir()
        val prefix = winePrefixDir()
        val wineBin = findWineBinary(root)
        val box64Bin = if (requiresBox64) findBox64Binary(root) else null
        val javaExe = findWindowsJavaExe(root)

        val missing = mutableListOf<String>()
        if (!isSupported) {
            missing.add("Unsupported 32-bit CPU ABI ($abiFolder). Virtual Windows Env requires arm64-v8a or x86_64.")
        } else {
            if (wineBin == null) {
                missing.add("Headless Wine binary missing (expected virtual_win_env/bin/wine64 or wine)")
            }
            if (requiresBox64 && box64Bin == null) {
                missing.add("Box64 emulator binary missing for ARM64 (expected virtual_win_env/bin/box64)")
            }
            if (javaExe == null) {
                missing.add("Windows OpenJDK javaw.exe missing (expected virtual_win_env/jre/bin/javaw.exe)")
            }
        }

        val ready = isSupported && missing.isEmpty()
        val summary = when {
            !isSupported -> "Unsupported ($abiFolder • requires 64-bit)"
            ready -> if (requiresBox64) {
                "Ready (Wine + Box64 + Windows Java • $abiFolder)"
            } else {
                "Ready (Native Wine + Windows Java • $abiFolder)"
            }
            else -> "Not Installed (${missing.size} missing • $abiFolder)"
        }

        return VirtualWinEnvStatus(
            isReady = ready,
            abiFolder = abiFolder,
            isSupportedAbi = isSupported,
            requiresBox64 = requiresBox64,
            rootDir = root,
            wineBinary = wineBin,
            box64Binary = box64Bin,
            windowsJavaExe = javaExe,
            winePrefixDir = prefix,
            missingComponents = missing,
            summaryLabel = summary
        )
    }

    suspend fun ensureEnvironmentInstalled(
        rawAbi: String = RuntimeUrls.detectPrimaryAbi(),
        onProgress: ((DownloadProgress) -> Unit)? = null
    ): Result<VirtualWinEnvStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val initial = inspectStatus(rawAbi)
            if (!initial.isSupportedAbi) {
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_601,
                    message = "Virtual Windows Env (Mojo Style) requires a 64-bit CPU (arm64-v8a or x86_64). Detected: ${initial.abiFolder}"
                )
            }
            if (initial.isReady) {
                prepareHeadlessWinePrefix(initial.rootDir, initial.winePrefixDir)
                onProgress?.invoke(
                    DownloadProgress(
                        isDownloading = false,
                        completedFiles = 1,
                        totalFiles = 1,
                        downloadedBytes = 1L,
                        totalBytes = 1L,
                        statusMessage = "Virtual Windows Env ready (${initial.abiFolder})"
                    )
                )
                return@runCatching initial
            }

            val spec = RuntimeUrls.resolvePackageForAbi(initial.abiFolder)
                ?: throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_601,
                    message = "No Virtual Windows Env package specification available for ${initial.abiFolder}"
                )

            val cacheFile = File(downloadsCacheDir(), spec.archiveName)
            try {
                onProgress?.invoke(
                    DownloadProgress(
                        isDownloading = true,
                        currentFileName = spec.archiveName,
                        completedFiles = 0,
                        totalFiles = 2,
                        statusMessage = "Downloading ${spec.description}..."
                    )
                )

                val startMs = System.currentTimeMillis()
                var lastEmitMs = 0L
                downloadWithManualRedirects(spec.downloadUrl, cacheFile) { downloaded, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastEmitMs >= PROGRESS_THROTTLE_MS || (total > 0L && downloaded >= total)) {
                        lastEmitMs = now
                        val elapsed = ((now - startMs) / 1000.0).coerceAtLeast(0.25)
                        onProgress?.invoke(
                            DownloadProgress(
                                isDownloading = true,
                                currentFileName = spec.archiveName,
                                completedFiles = 0,
                                totalFiles = 2,
                                downloadedBytes = downloaded,
                                totalBytes = total.coerceAtLeast(downloaded),
                                speedBytesPerSec = (downloaded / elapsed).toLong(),
                                statusMessage = "Downloading ${spec.archiveName} (${spec.abiFolder})..."
                            )
                        )
                    }
                }

                onProgress?.invoke(
                    DownloadProgress(
                        isDownloading = true,
                        currentFileName = spec.archiveName,
                        completedFiles = 1,
                        totalFiles = 2,
                        statusMessage = "Extracting Virtual Windows Env to virtual_win_env/..."
                    )
                )

                FileInputStream(cacheFile).use { fis ->
                    installFromStream(
                        inputStream = fis,
                        archiveName = spec.archiveName,
                        totalBytes = cacheFile.length(),
                        rawAbi = rawAbi,
                        onExtractProgress = { readBytes, total ->
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= PROGRESS_THROTTLE_MS || (total > 0L && readBytes >= total)) {
                                lastEmitMs = now
                                onProgress?.invoke(
                                    DownloadProgress(
                                        isDownloading = true,
                                        currentFileName = spec.archiveName,
                                        completedFiles = 1,
                                        totalFiles = 2,
                                        downloadedBytes = readBytes,
                                        totalBytes = total.coerceAtLeast(readBytes),
                                        statusMessage = "Extracting Wine + Box64 + Windows JRE..."
                                    )
                                )
                            }
                        }
                    )
                }
            } catch (e: LauncherModuleException) {
                throw e
            } catch (t: Throwable) {
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_601,
                    message = buildString {
                        appendLine("Failed to download or extract Virtual Windows Env (${spec.archiveName}) for ${spec.abiFolder}.")
                        appendLine("URL: ${spec.downloadUrl}")
                        appendLine("Reason: ${t.message ?: t::class.java.simpleName}")
                        append("Tip: You can also manually import a headless Wine/Box64 .tar.xz or .zip archive from Settings -> Execution Environment.")
                    },
                    cause = t
                )
            } finally {
                runCatching { if (cacheFile.exists()) cacheFile.delete() }
            }
        }
    }

    suspend fun importFromUri(
        uri: Uri,
        rawAbi: String = RuntimeUrls.detectPrimaryAbi(),
        onProgress: ((DownloadProgress) -> Unit)? = null
    ): Result<VirtualWinEnvStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val (displayName, fileSize) = queryUriMetadata(uri)
            val archiveName = displayName ?: uri.lastPathSegment ?: "virtual_win_env.tar.xz"
            val startMs = System.currentTimeMillis()
            var lastEmitMs = 0L

            onProgress?.invoke(
                DownloadProgress(
                    isDownloading = true,
                    currentFileName = archiveName,
                    completedFiles = 0,
                    totalFiles = 1,
                    downloadedBytes = 0L,
                    totalBytes = fileSize.coerceAtLeast(0L),
                    statusMessage = "Importing $archiveName..."
                )
            )

            val stream = context.contentResolver.openInputStream(uri)
                ?: throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_601,
                    message = "Unable to open selected Virtual Windows Env archive: $uri"
                )

            stream.use { input ->
                installFromStream(
                    inputStream = input,
                    archiveName = archiveName,
                    totalBytes = fileSize,
                    rawAbi = rawAbi,
                    onExtractProgress = { readBytes, total ->
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= PROGRESS_THROTTLE_MS || (total > 0L && readBytes >= total)) {
                            lastEmitMs = now
                            val elapsed = ((now - startMs) / 1000.0).coerceAtLeast(0.25)
                            onProgress?.invoke(
                                DownloadProgress(
                                    isDownloading = true,
                                    currentFileName = archiveName,
                                    completedFiles = 0,
                                    totalFiles = 1,
                                    downloadedBytes = readBytes,
                                    totalBytes = total.coerceAtLeast(readBytes),
                                    speedBytesPerSec = (readBytes / elapsed).toLong(),
                                    statusMessage = "Extracting $archiveName..."
                                )
                            )
                        }
                    }
                )
            }
        }
    }

    /**
     * Streams a `.tar.xz`, `.tar.gz`, or `.zip` Virtual Windows Env package into `virtual_win_env/`
     * safely, sets executable bits on Linux binaries/libs, creates a minimal headless `prefix/`,
     * and validates Wine, Box64 (ARM64), and `javaw.exe`.
     */
    fun installFromStream(
        inputStream: InputStream,
        archiveName: String?,
        totalBytes: Long = -1L,
        rawAbi: String = RuntimeUrls.detectPrimaryAbi(),
        onExtractProgress: (Long, Long) -> Unit = { _, _ -> }
    ): VirtualWinEnvStatus {
        val abiFolder = RuntimeUrls.normalizeAbiFolder(rawAbi)
        if (!RuntimeUrls.isVirtualWinSupportedAbi(abiFolder)) {
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_601,
                message = "Virtual Windows Env requires 64-bit CPU (arm64-v8a or x86_64), got: $abiFolder"
            )
        }

        val root = rootDir()
        val stagingDir = File(context.filesDir, "${DIR_VIRTUAL_WIN_ENV}_staging")
        cleanDirectory(stagingDir)
        stagingDir.mkdirs()

        try {
            val counting = CountingInputStream(inputStream) { read ->
                onExtractProgress(read, totalBytes)
            }
            val buffered = BufferedInputStream(counting, 32 * 1024)
            val format = detectArchiveFormat(buffered, archiveName)
            when (format) {
                ArchiveFormat.TAR_XZ -> {
                    XZCompressorInputStream(buffered).use { xzIn ->
                        extractTarStream(xzIn, stagingDir)
                    }
                }
                ArchiveFormat.TAR_GZ -> {
                    GZIPInputStream(buffered).use { gzIn ->
                        extractTarStream(gzIn, stagingDir)
                    }
                }
                ArchiveFormat.ZIP -> {
                    extractZipStream(buffered, stagingDir)
                }
            }

            val resolvedRoot = resolveExtractedEnvRoot(stagingDir)
            cleanDirectory(root)
            moveDirectoryContents(resolvedRoot, root)
            applyExecutablePermissions(root)
            prepareHeadlessWinePrefix(root, winePrefixDir())

            val verified = inspectStatus(rawAbi)
            if (!verified.isReady) {
                throw LauncherModuleException(
                    errorCode = ErrorCode.ERR_601,
                    message = "Extracted Virtual Windows Env is incomplete:\n${verified.formatReport()}"
                )
            }
            return verified
        } catch (e: LauncherModuleException) {
            throw e
        } catch (t: Throwable) {
            throw LauncherModuleException(
                errorCode = ErrorCode.ERR_601,
                message = "Failed to extract Virtual Windows Env archive (${archiveName.orEmpty()}): ${t.message}",
                cause = t
            )
        } finally {
            cleanDirectory(stagingDir)
        }
    }

    fun prepareHeadlessWinePrefix(root: File, prefixDir: File) {
        prefixDir.mkdirs()
        File(prefixDir, "drive_c/users/Public/AppData/Roaming/.minecraft").mkdirs()
        File(prefixDir, "drive_c/windows/temp").mkdirs()
        val dosDevices = File(prefixDir, "dosdevices").apply { mkdirs() }
        val cDrive = File(dosDevices, "c:")
        if (!cDrive.exists()) {
            runCatching { Os.symlink("../drive_c", cDrive.absolutePath) }
        }
        val zDrive = File(dosDevices, "z:")
        if (!zDrive.exists()) {
            runCatching { Os.symlink("/", zDrive.absolutePath) }
        }
        // Marker confirming headless prefix initialization (no desktop explorer/WM spawned)
        val headlessMarker = File(root, ".headless_prefix_ready")
        if (!headlessMarker.exists()) {
            runCatching { headlessMarker.writeText("headless=1\nwinver=win10\n") }
        }
    }

    fun findWineBinary(root: File): File? {
        if (!root.exists()) return null
        val direct = listOf(
            File(root, "bin/wine64"),
            File(root, "bin/wine"),
            File(root, "wine/bin/wine64"),
            File(root, "wine/bin/wine")
        ).firstOrNull { it.exists() && it.isFile }
        if (direct != null) return direct
        return root.walkTopDown()
            .maxDepth(4)
            .firstOrNull { it.isFile && (it.name == "wine64" || it.name == "wine") }
    }

    fun findBox64Binary(root: File): File? {
        if (!root.exists()) return null
        val direct = listOf(
            File(root, "bin/box64"),
            File(root, "box64/bin/box64")
        ).firstOrNull { it.exists() && it.isFile }
        if (direct != null) return direct
        return root.walkTopDown()
            .maxDepth(4)
            .firstOrNull { it.isFile && it.name == "box64" }
    }

    fun findWindowsJavaExe(root: File): File? {
        if (!root.exists()) return null
        val direct = listOf(
            File(root, "jre/bin/javaw.exe"),
            File(root, "java/bin/javaw.exe"),
            File(root, "win_jre/bin/javaw.exe"),
            File(root, "openjdk/bin/javaw.exe"),
            File(root, "bin/javaw.exe"),
            File(root, "jre/bin/java.exe"),
            File(root, "bin/java.exe")
        ).firstOrNull { it.exists() && it.isFile }
        if (direct != null) return direct
        return root.walkTopDown()
            .maxDepth(5)
            .firstOrNull { it.isFile && (it.name.equals("javaw.exe", ignoreCase = true) || it.name.equals("java.exe", ignoreCase = true)) }
    }

    private fun resolveExtractedEnvRoot(stagingDir: File): File {
        if (hasEnvMarkers(stagingDir)) return stagingDir
        val topDirs = stagingDir.listFiles()?.filter { it.isDirectory }.orEmpty()
        for (dir in topDirs) {
            if (hasEnvMarkers(dir)) return dir
        }
        if (topDirs.size == 1) {
            return topDirs.first()
        }
        return stagingDir
    }

    private fun hasEnvMarkers(dir: File): Boolean =
        File(dir, "bin").isDirectory ||
            File(dir, "wine").isDirectory ||
            File(dir, "jre").isDirectory ||
            File(dir, "prefix").isDirectory

    private fun downloadWithManualRedirects(
        initialUrl: String,
        destination: File,
        onBytesProgress: (Long, Long) -> Unit
    ) {
        destination.parentFile?.mkdirs()
        val tempFile = File(destination.parentFile, "${destination.name}.part")
        var currentUrl = initialUrl
        var redirects = 0

        while (true) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 45_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", RuntimeUrls.USER_AGENT)
                setRequestProperty("Accept", "*/*")
            }

            try {
                val code = conn.responseCode
                if (code in listOf(
                        HttpURLConnection.HTTP_MOVED_PERM,
                        HttpURLConnection.HTTP_MOVED_TEMP,
                        HttpURLConnection.HTTP_SEE_OTHER,
                        307,
                        308
                    )
                ) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("Redirect ($code) missing Location header from $currentUrl")
                    if (++redirects > MAX_REDIRECTS) {
                        throw IOException("Too many HTTP redirects (> $MAX_REDIRECTS) for $initialUrl")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }

                if (code !in 200..299) {
                    throw IOException("HTTP $code downloading Virtual Windows Env from $currentUrl")
                }

                val totalBytes = conn.contentLengthLong
                val buffer = ByteArray(16 * 1024)
                var downloaded = 0L

                BufferedInputStream(conn.inputStream, 16 * 1024).use { input ->
                    FileOutputStream(tempFile).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            onBytesProgress(downloaded, totalBytes)
                        }
                    }
                }

                if (destination.exists()) destination.delete()
                if (!tempFile.renameTo(destination)) {
                    tempFile.copyTo(destination, overwrite = true)
                    tempFile.delete()
                }
                return
            } finally {
                conn.disconnect()
            }
        }
    }

    private enum class ArchiveFormat {
        TAR_XZ,
        TAR_GZ,
        ZIP
    }

    private fun detectArchiveFormat(bufferedStream: BufferedInputStream, fileName: String?): ArchiveFormat {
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
        if (read >= 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte()) {
            return ArchiveFormat.TAR_GZ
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
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> ArchiveFormat.TAR_GZ
            lower.endsWith(".zip") -> ArchiveFormat.ZIP
            else -> throw IOException(
                "Unsupported archive format (${fileName ?: "unknown"}). Expected .tar.xz, .tar.gz, or .zip."
            )
        }
    }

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

    fun applyExecutablePermissions(rootDir: File) {
        rootDir.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            val path = file.absolutePath.replace('\\', '/')
            val lower = file.name.lowercase()
            if (path.contains("/bin/") ||
                lower.endsWith(".so") ||
                lower.contains(".so.") ||
                lower.endsWith(".exe") ||
                lower.endsWith(".dll") ||
                lower == "wine" ||
                lower == "wine64" ||
                lower == "wineserver" ||
                lower == "box64"
            ) {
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

    private fun queryUriMetadata(uri: Uri): Pair<String?, Long> {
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

    companion object {
        const val DIR_VIRTUAL_WIN_ENV = "virtual_win_env"
        private const val BUFFER_SIZE = 16 * 1024
        private const val MAX_REDIRECTS = 8
        private const val PROGRESS_THROTTLE_MS = 120L
    }
}
