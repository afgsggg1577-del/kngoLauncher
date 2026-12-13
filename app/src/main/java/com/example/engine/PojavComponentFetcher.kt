package com.example.engine

import android.content.Context
import android.os.Build
import android.system.Os
import com.example.ErrorCode
import com.example.LauncherModuleException
import com.example.data.model.DownloadProgress
import com.example.data.model.JvmRuntime
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

data class PojavFetchResult(
    val runtime: JvmRuntime,
    val detectedAbi: String,
    val runtimeDir: File,
    val nativesDir: File,
    val jvmLibrary: File,
    val javaBinary: File,
    val lwjglWrapperJar: File?,
    val extractedNativeLibs: List<File>,
    val compatibilityNotice: String? = null
)

/**
 * Automated Open-Source Runtime & Native Library Fetcher for **kngoLauncher v3.0**.
 *
 * Queries PojavLauncherTeam's open-source GitHub Releases API:
 *  - `PojavLauncherTeam/android-openjdk-build-multiarch` (JRE 8 / JRE 17 / JRE 21 `.tar.xz`/`.zip`)
 *  - `PojavLauncherTeam/PojavLauncher` (pre-compiled `libgl4es_114.so`, `liblwjgl.so`,
 *    `liblwjgl_opengl.so`, `liblwjgl_stb.so`, `libopenal.so`, `libawt_xawt.so`, `lwjgl.jar`)
 *
 * Uses `HttpURLConnection` with manual cross-host HTTP redirect handling (`301`/`302`/`307`/`308`)
 * and `User-Agent: kngoLauncher-v3`. Streams extraction on `Dispatchers.IO`, enforces
 * `setExecutable(true)`, validates `bin/java`, `libjvm.so`, and ELF `.so` headers, and surfaces
 * any failure as [LauncherModuleException] (`ERR-201`).
 */
class PojavComponentFetcher(
    private val context: Context,
    private val moshi: Moshi = Moshi.Builder().build()
) {
    private val _progress = MutableStateFlow(DownloadProgress())
    val progress: StateFlow<DownloadProgress> = _progress.asStateFlow()

    private val releaseListAdapter = moshi.adapter<List<GitHubReleaseDto>>(
        Types.newParameterizedType(List::class.java, GitHubReleaseDto::class.java)
    )
    private val singleReleaseAdapter = moshi.adapter(GitHubReleaseDto::class.java)

    fun runtimesRootDir(): File = File(context.filesDir, "runtimes").apply { mkdirs() }

    fun runtimeDir(runtime: JvmRuntime): File = File(runtimesRootDir(), runtime.directoryName)

    fun nativesDir(abi: String = detectDeviceAbiFolder()): File =
        File(context.filesDir, "natives/$abi").apply { mkdirs() }

    fun downloadsCacheDir(): File = File(context.filesDir, "runtime_cache").apply { mkdirs() }

    fun detectPrimaryAbi(): String =
        Build.SUPPORTED_ABIS?.firstOrNull()?.takeIf { it.isNotBlank() } ?: "arm64-v8a"

    fun detectDeviceAbiFolder(abi: String = detectPrimaryAbi()): String =
        mapAbiToAndroidFolder(abi)

    fun is32BitDevice(): Boolean {
        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        if (abis.isEmpty()) return is32BitAbi(detectPrimaryAbi())
        val has64Bit = abis.any {
            val lower = it.lowercase()
            lower.contains("arm64") || lower.contains("aarch64") ||
                lower.contains("x86_64") || lower.contains("amd64")
        }
        return !has64Bit
    }

    /**
     * Ensures the requested [runtime] (`jre8` / `jre17` / `jre21`) and all required PojavLauncherTeam
     * native libraries (`libgl4es_114.so`, `liblwjgl.so`, `liblwjgl_opengl.so`, `liblwjgl_stb.so`,
     * `libopenal.so`, `libawt_xawt.so`, plus `lwjgl.jar` if packaged) are installed and verified.
     */
    suspend fun ensureComponentsInstalled(
        runtime: JvmRuntime = JvmRuntime.JAVA_21,
        primaryAbi: String = detectPrimaryAbi(),
        onProgress: ((DownloadProgress) -> Unit)? = null
    ): Result<PojavFetchResult> = withContext(Dispatchers.IO) {
        runCatching {
            try {
                val abiFolder = mapAbiToAndroidFolder(primaryAbi)
                val cacheDir = downloadsCacheDir()
                val runtimeManager = JavaRuntimeManager(context)
                val targetRuntimeDir = runtimeDir(runtime)
                val targetNativesDir = nativesDir(abiFolder)

                var activeRuntime = runtime
                var compatibilityNotice: String? = null

                val needsJre = !hasValidJre(targetRuntimeDir)
                val missingNatives = missingNativeLibraries(targetNativesDir, targetRuntimeDir)

                if (!needsJre && missingNatives.isEmpty()) {
                    mirrorAwtFromRuntimeIfNeeded(targetRuntimeDir, targetNativesDir)
                    val jvmLib = findJvmLibrary(targetRuntimeDir, primaryAbi)
                        ?: throw IOException("libjvm.so missing inside ${targetRuntimeDir.absolutePath}")
                    val javaBin = findJavaBinary(targetRuntimeDir)
                        ?: throw IOException("bin/java missing inside ${targetRuntimeDir.absolutePath}")
                    val lwjglJar = File(targetNativesDir, LWJGL_WRAPPER_JAR_NAME).takeIf { it.exists() && it.length() > 0L }
                    val existingLibs = REQUIRED_COMPONENT_LIBS.mapNotNull { name ->
                        File(targetNativesDir, name).takeIf { it.exists() }
                    }
                    publishProgress(
                        DownloadProgress(
                            isDownloading = false,
                            completedFiles = 2,
                            totalFiles = 2,
                            downloadedBytes = 1L,
                            totalBytes = 1L,
                            statusMessage = "Pojav runtime & OpenGL natives verified"
                        ),
                        onProgress
                    )
                    return@runCatching PojavFetchResult(
                        runtime = activeRuntime,
                        detectedAbi = abiFolder,
                        runtimeDir = targetRuntimeDir,
                        nativesDir = targetNativesDir,
                        jvmLibrary = jvmLib,
                        javaBinary = javaBin,
                        lwjglWrapperJar = lwjglJar,
                        extractedNativeLibs = existingLibs
                    )
                }

                // Step 1: Fetch & extract JRE runtime (tar.xz / zip) if missing
                if (needsJre) {
                    publishProgress(
                        DownloadProgress(
                            isDownloading = true,
                            currentFileName = runtime.directoryName,
                            completedFiles = 0,
                            totalFiles = 2,
                            statusMessage = "Querying PojavLauncherTeam OpenJDK releases ($abiFolder)..."
                        ),
                        onProgress
                    )

                    val jreDescriptor = resolveJreReleaseAsset(runtime, primaryAbi)
                    activeRuntime = jreDescriptor.fallbackRuntime ?: runtime
                    if (jreDescriptor.isUnsupportedOn32Bit) {
                        compatibilityNotice = jreDescriptor.compatibilityNotice
                    }
                    val actualRuntimeDir = runtimeDir(activeRuntime)
                    val archiveFile = File(cacheDir, jreDescriptor.fileName)
                    val startMs = System.currentTimeMillis()
                    var lastEmitMs = 0L

                    downloadWithManualRedirects(
                        initialUrl = jreDescriptor.downloadUrl,
                        destination = archiveFile,
                        detectedAbi = abiFolder
                    ) { downloaded, total ->
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= PROGRESS_THROTTLE_MS || (total > 0L && downloaded >= total)) {
                            lastEmitMs = now
                            val elapsed = ((now - startMs) / 1000.0).coerceAtLeast(0.25)
                            publishProgress(
                                DownloadProgress(
                                    isDownloading = true,
                                    currentFileName = jreDescriptor.fileName,
                                    completedFiles = 0,
                                    totalFiles = 2,
                                    downloadedBytes = downloaded,
                                    totalBytes = total.coerceAtLeast(jreDescriptor.expectedSize).coerceAtLeast(downloaded),
                                    speedBytesPerSec = (downloaded / elapsed).toLong(),
                                    statusMessage = "Downloading ${activeRuntime.displayName} ($abiFolder)..."
                                ),
                                onProgress
                            )
                        }
                    }

                    publishProgress(
                        DownloadProgress(
                            isDownloading = true,
                            currentFileName = jreDescriptor.fileName,
                            completedFiles = 1,
                            totalFiles = 2,
                            statusMessage = "Extracting ${activeRuntime.displayName} to runtimes/${activeRuntime.directoryName}..."
                        ),
                        onProgress
                    )
                    extractArchiveStreaming(archiveFile, actualRuntimeDir)
                    archiveFile.delete()
                    applyExecutablePermissions(actualRuntimeDir)
                }

                // Step 2: Fetch & extract native graphics/audio/LWJGL components if missing
                val resolvedRuntimeDir = runtimeDir(activeRuntime)
                if (missingNativeLibraries(targetNativesDir, resolvedRuntimeDir).isNotEmpty()) {
                    publishProgress(
                        DownloadProgress(
                            isDownloading = true,
                            currentFileName = "PojavLauncher-$abiFolder",
                            completedFiles = 1,
                            totalFiles = 2,
                            statusMessage = "Querying PojavLauncherTeam natives ($abiFolder)..."
                        ),
                        onProgress
                    )

                    val nativesDescriptor = resolvePojavNativesAsset(primaryAbi)
                    val bundleFile = File(cacheDir, nativesDescriptor.assetName)
                    val startMs = System.currentTimeMillis()
                    var lastEmitMs = 0L

                    downloadWithManualRedirects(
                        initialUrl = nativesDescriptor.downloadUrl,
                        destination = bundleFile,
                        detectedAbi = abiFolder
                    ) { downloaded, total ->
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= PROGRESS_THROTTLE_MS || (total > 0L && downloaded >= total)) {
                            lastEmitMs = now
                            val elapsed = ((now - startMs) / 1000.0).coerceAtLeast(0.25)
                            publishProgress(
                                DownloadProgress(
                                    isDownloading = true,
                                    currentFileName = nativesDescriptor.assetName,
                                    completedFiles = 1,
                                    totalFiles = 2,
                                    downloadedBytes = downloaded,
                                    totalBytes = total.coerceAtLeast(nativesDescriptor.expectedSize).coerceAtLeast(downloaded),
                                    speedBytesPerSec = (downloaded / elapsed).toLong(),
                                    statusMessage = "Downloading GL4ES & LWJGL binaries ($abiFolder)..."
                                ),
                                onProgress
                            )
                        }
                    }

                    publishProgress(
                        DownloadProgress(
                            isDownloading = true,
                            currentFileName = "libgl4es_114.so",
                            completedFiles = 2,
                            totalFiles = 2,
                            statusMessage = "Extracting native libraries & lwjgl.jar ($abiFolder)..."
                        ),
                        onProgress
                    )
                    extractPojavNativeComponents(
                        bundleArchive = bundleFile,
                        targetNativesDir = targetNativesDir,
                        primaryAbi = primaryAbi
                    )
                    bundleFile.delete()
                }

                // Mirror libawt_xawt.so from JRE if the APK bundle didn't include a duplicate copy
                mirrorAwtFromRuntimeIfNeeded(resolvedRuntimeDir, targetNativesDir)
                applyExecutablePermissions(resolvedRuntimeDir)
                applyExecutablePermissions(targetNativesDir)

                // Step 3: Strict post-extraction verification (bin/java, libjvm.so, and ELF .so headers)
                val jvmLib = findJvmLibrary(resolvedRuntimeDir, primaryAbi)
                    ?: throw IOException("libjvm.so verification failed in ${resolvedRuntimeDir.absolutePath}")
                val javaBin = findJavaBinary(resolvedRuntimeDir)
                    ?: throw IOException("bin/java verification failed in ${resolvedRuntimeDir.absolutePath}")

                val postMissing = missingNativeLibraries(targetNativesDir, resolvedRuntimeDir)
                if (postMissing.isNotEmpty()) {
                    throw IOException(
                        "Missing extracted native binaries in ${targetNativesDir.absolutePath}: ${postMissing.joinToString()}"
                    )
                }

                REQUIRED_SO_LIBS.forEach { soName ->
                    val soFile = File(targetNativesDir, soName)
                    if (soFile.exists() && !runtimeManager.isValidElfBinary(soFile)) {
                        throw IOException("Invalid ELF header in extracted library: ${soFile.absolutePath}")
                    }
                    if (soFile.exists()) markFileExecutable(soFile)
                }
                markFileExecutable(javaBin)
                markFileExecutable(jvmLib)

                val lwjglJar = File(targetNativesDir, LWJGL_WRAPPER_JAR_NAME).takeIf { it.exists() && it.length() > 0L }
                val extractedLibs = REQUIRED_COMPONENT_LIBS.mapNotNull { name ->
                    File(targetNativesDir, name).takeIf { it.exists() }
                }

                publishProgress(
                    DownloadProgress(
                        isDownloading = false,
                        currentFileName = "",
                        completedFiles = 2,
                        totalFiles = 2,
                        downloadedBytes = 1L,
                        totalBytes = 1L,
                        statusMessage = compatibilityNotice ?: "${activeRuntime.displayName} & GL4ES components ready"
                    ),
                    onProgress
                )

                PojavFetchResult(
                    runtime = activeRuntime,
                    detectedAbi = abiFolder,
                    runtimeDir = resolvedRuntimeDir,
                    nativesDir = targetNativesDir,
                    jvmLibrary = jvmLib,
                    javaBinary = javaBin,
                    lwjglWrapperJar = lwjglJar,
                    extractedNativeLibs = extractedLibs,
                    compatibilityNotice = compatibilityNotice
                )
            } catch (t: Throwable) {
                publishProgress(
                    DownloadProgress(
                        isDownloading = false,
                        statusMessage = "[ERR-201] Runtime fetch failed: ${t.message}"
                    ),
                    onProgress
                )
                if (t is LauncherModuleException) throw t
                val code = if (is32BitDevice() && runtime != JvmRuntime.JAVA_8) {
                    ErrorCode.ERR_202
                } else {
                    ErrorCode.ERR_201
                }
                throw LauncherModuleException(
                    errorCode = code,
                    message = t.message ?: "Failed to fetch or extract PojavLauncher runtime components",
                    cause = t
                )
            }
        }
    }

    /**
     * Convenience entry point on first launch: ensures the default Java runtime (`JAVA_21`) and
     * all PojavLauncherTeam graphics/LWJGL binaries are downloaded cleanly if not yet present.
     */
    suspend fun ensureDefaultComponentsOnFirstLaunch(
        onProgress: ((DownloadProgress) -> Unit)? = null
    ): Result<PojavFetchResult> {
        val defaultRuntime = if (is32BitDevice()) JvmRuntime.JAVA_8 else JvmRuntime.JAVA_21
        return ensureComponentsInstalled(
            runtime = defaultRuntime,
            primaryAbi = detectPrimaryAbi(),
            onProgress = onProgress
        )
    }

    fun hasAllCoreComponents(runtime: JvmRuntime, primaryAbi: String = detectPrimaryAbi()): Boolean {
        val abiFolder = mapAbiToAndroidFolder(primaryAbi)
        val rDir = runtimeDir(runtime)
        val nDir = nativesDir(abiFolder)
        return hasValidJre(rDir) && missingNativeLibraries(nDir, rDir).isEmpty()
    }

    private fun hasValidJre(runtimeDir: File): Boolean =
        findJavaBinary(runtimeDir) != null && findJvmLibrary(runtimeDir, detectPrimaryAbi()) != null

    private fun missingNativeLibraries(nativesDir: File, runtimeDir: File): List<String> {
        val missing = mutableListOf<String>()
        REQUIRED_SO_LIBS.forEach { libName ->
            val target = File(nativesDir, libName)
            if (libName == "libawt_xawt.so") {
                val existsInNatives = target.exists() && target.length() >= 64L
                val existsInJre = findFileRecursively(runtimeDir, "libawt_xawt.so") != null
                if (!existsInNatives && !existsInJre) {
                    missing.add(libName)
                }
            } else if (!target.exists() || target.length() < 64L) {
                missing.add(libName)
            }
        }
        return missing
    }

    private fun mirrorAwtFromRuntimeIfNeeded(runtimeDir: File, nativesDir: File) {
        val dest = File(nativesDir, "libawt_xawt.so")
        if (dest.exists() && dest.length() >= 64L) return
        val inJre = findFileRecursively(runtimeDir, "libawt_xawt.so") ?: return
        runCatching {
            inJre.copyTo(dest, overwrite = true)
            markFileExecutable(dest)
        }
    }

    private fun findFileRecursively(root: File, targetFileName: String): File? {
        if (!root.exists() || !root.isDirectory) return null
        return root.walkTopDown()
            .maxDepth(5)
            .firstOrNull { it.isFile && it.name == targetFileName }
    }

    fun findJavaBinary(dir: File): File? =
        listOf(File(dir, "bin/java"), File(dir, "jre/bin/java"))
            .firstOrNull { it.exists() && it.isFile }

    fun findJvmLibrary(dir: File, abi: String = detectPrimaryAbi()): File? {
        val subArch = mapAbiToJreLibSubArch(abi)
        val direct = listOf(
            File(dir, "lib/server/libjvm.so"),
            File(dir, "lib/$subArch/server/libjvm.so"),
            File(dir, "lib/$subArch/client/libjvm.so"),
            File(dir, "jre/lib/$subArch/server/libjvm.so"),
            File(dir, "jre/lib/server/libjvm.so")
        ).firstOrNull { it.exists() && it.isFile }
        if (direct != null) return direct
        return findFileRecursively(dir, "libjvm.so")
    }

    suspend fun resolveJreReleaseAsset(
        runtime: JvmRuntime,
        primaryAbi: String = detectPrimaryAbi()
    ): RuntimeArchiveDescriptor = withContext(Dispatchers.IO) {
        val androidAbi = mapAbiToAndroidFolder(primaryAbi)
        val archToken = mapAbiToOpenJdkArch(primaryAbi)
        val errors = mutableListOf<String>()

        // 1. Primary: PojavLauncherTeam/android-openjdk-build-multiarch
        val primaryReleases = try {
            fetchReleasesList(OPENJDK_RELEASES_API, androidAbi)
        } catch (err: RuntimeDownloadException) {
            errors.add("Primary API (${err.httpCode ?: "I/O"}) ${err.attemptedUrl}: ${err.message}")
            null
        }
        if (primaryReleases != null) {
            matchRuntimeAsset(primaryReleases, runtime, archToken, androidAbi, primaryAbi, isFallback = false)
                ?.let { return@withContext it }
            errors.add("No JRE ${runtime.majorVersion} asset matched ABI $androidAbi in OpenJDK multiarch releases")
        }

        // 2. Fallback: FoldCraftLauncher/FCL-Runtime
        val fallbackReleases = try {
            fetchReleasesList(FCL_RUNTIME_RELEASES_API, androidAbi)
        } catch (err: RuntimeDownloadException) {
            errors.add("Fallback API (${err.httpCode ?: "I/O"}) ${err.attemptedUrl}: ${err.message}")
            null
        }
        if (fallbackReleases != null) {
            matchRuntimeAsset(fallbackReleases, runtime, archToken, androidAbi, primaryAbi, isFallback = true)
                ?.let { return@withContext it }
            errors.add("No JRE ${runtime.majorVersion} asset matched ABI $androidAbi in FCL fallback releases")
        }

        throw RuntimeDownloadException(
            httpCode = null,
            attemptedUrl = OPENJDK_RELEASES_API,
            detectedAbi = androidAbi,
            message = "Unable to resolve JRE ${runtime.majorVersion} for $androidAbi.\n" + errors.joinToString("\n")
        )
    }

    suspend fun resolvePojavNativesAsset(
        primaryAbi: String = detectPrimaryAbi()
    ): PojavNativesDescriptor = withContext(Dispatchers.IO) {
        val androidAbi = mapAbiToAndroidFolder(primaryAbi)
        val errors = mutableListOf<String>()

        // 1. PojavLauncherTeam/PojavLauncher releases feed
        try {
            val releases = fetchReleasesList(POJAV_RELEASES_API, androidAbi)
            for (release in releases) {
                if (release.draft) continue
                parsePojavBundleAsset(release, androidAbi)?.let { return@withContext it }
            }
            errors.add("PojavLauncher releases feed had no APK/ZIP bundle matching $androidAbi")
        } catch (err: RuntimeDownloadException) {
            errors.add("PojavLauncher releases (${err.httpCode ?: "I/O"}): ${err.message}")
        }

        // 2. PojavLauncherTeam/PojavLauncher latest release endpoint
        try {
            val latestJson = fetchTextWithManualRedirects(
                initialUrl = POJAV_LATEST_RELEASE_API,
                detectedAbi = androidAbi,
                acceptHeader = "application/vnd.github+json"
            )
            singleReleaseAdapter.fromJson(latestJson)?.let { rel ->
                parsePojavBundleAsset(rel, androidAbi)?.let { return@withContext it }
            }
        } catch (err: RuntimeDownloadException) {
            errors.add("PojavLauncher latest (${err.httpCode ?: "I/O"}): ${err.message}")
        }

        throw RuntimeDownloadException(
            httpCode = null,
            attemptedUrl = POJAV_RELEASES_API,
            detectedAbi = androidAbi,
            message = "Unable to resolve PojavLauncher native graphics/LWJGL bundle for $androidAbi.\n" +
                errors.joinToString("\n")
        )
    }

    fun extractPojavNativeComponents(
        bundleArchive: File,
        targetNativesDir: File,
        primaryAbi: String = detectPrimaryAbi()
    ): List<File> = extractNativeComponentsFromBundle(
        bundleArchive = bundleArchive,
        targetNativesDir = targetNativesDir,
        primaryAbi = primaryAbi,
        supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty()
    )

    private fun extractArchiveStreaming(archiveFile: File, targetDir: File) {
        targetDir.mkdirs()
        val lower = archiveFile.name.lowercase()
        when {
            lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> {
                BufferedInputStream(FileInputStream(archiveFile)).use { fis ->
                    XZInputStream(fis).use { xzis ->
                        extractTarStream(xzis, targetDir)
                    }
                }
            }
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> {
                GZIPInputStream(BufferedInputStream(FileInputStream(archiveFile))).use { gis ->
                    extractTarStream(gis, targetDir)
                }
            }
            lower.endsWith(".zip") -> {
                extractZipStream(archiveFile, targetDir)
            }
            else -> throw IOException("Unsupported runtime archive format: ${archiveFile.name}")
        }
    }

    private fun extractTarStream(input: InputStream, targetDir: File) {
        val canonicalRoot = targetDir.canonicalPath
        val canonicalPrefix = if (canonicalRoot.endsWith(File.separator)) {
            canonicalRoot
        } else {
            canonicalRoot + File.separator
        }
        val buffer = ByteArray(STREAM_BUFFER_BYTES)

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
                                val n = tais.read(buffer)
                                if (n == -1) break
                                out.write(buffer, 0, n)
                            }
                        }
                        if ((entry.mode and 0b001_000_000) != 0) {
                            markFileExecutable(outFile)
                        }
                    }
                }
            }
        }
    }

    private fun extractZipStream(archive: File, targetDir: File) {
        val canonicalRoot = targetDir.canonicalPath
        val canonicalPrefix = if (canonicalRoot.endsWith(File.separator)) {
            canonicalRoot
        } else {
            canonicalRoot + File.separator
        }
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val outFile = File(targetDir, entry.name)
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

    private fun applyExecutablePermissions(rootDir: File) {
        if (!rootDir.exists()) return
        rootDir.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            val path = file.absolutePath
            if (path.contains("/bin/") || file.name.endsWith(".so") || file.name == "java") {
                markFileExecutable(file)
            }
        }
    }

    private fun markFileExecutable(file: File) {
        runCatching { file.setExecutable(true, false) }
        runCatching { Os.chmod(file.absolutePath, 0b111_101_101) }
    }

    private fun fetchReleasesList(apiUrl: String, detectedAbi: String): List<GitHubReleaseDto> {
        val body = fetchTextWithManualRedirects(
            initialUrl = apiUrl,
            detectedAbi = detectedAbi,
            acceptHeader = "application/vnd.github+json"
        )
        return releaseListAdapter.fromJson(body) ?: throw RuntimeDownloadException(
            httpCode = 200,
            attemptedUrl = apiUrl,
            detectedAbi = detectedAbi,
            message = "Invalid JSON array returned by $apiUrl"
        )
    }

    fun fetchTextWithManualRedirects(
        initialUrl: String,
        detectedAbi: String,
        acceptHeader: String? = null
    ): String {
        val (connection, finalUrl) = openConnectionWithManualRedirects(
            initialUrl = initialUrl,
            detectedAbi = detectedAbi,
            acceptHeader = acceptHeader
        )
        return try {
            BufferedReader(InputStreamReader(connection.inputStream)).use { it.readText() }
        } catch (io: IOException) {
            if (io is RuntimeDownloadException) throw io
            throw RuntimeDownloadException(
                httpCode = runCatching { connection.responseCode }.getOrNull(),
                attemptedUrl = finalUrl,
                detectedAbi = detectedAbi,
                message = "Failed reading $finalUrl (ABI=$detectedAbi): ${io.message}",
                cause = io
            )
        } finally {
            connection.disconnect()
        }
    }

    fun downloadWithManualRedirects(
        initialUrl: String,
        destination: File,
        detectedAbi: String,
        onBytesProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): File {
        if (initialUrl.isBlank()) {
            throw RuntimeDownloadException(
                httpCode = null,
                attemptedUrl = initialUrl,
                detectedAbi = detectedAbi,
                message = "Empty component URL for ABI $detectedAbi"
            )
        }
        destination.absoluteFile.parentFile?.mkdirs()
        val partFile = File(destination.absoluteFile.parentFile, "${destination.name}.part")
        if (partFile.exists()) partFile.delete()

        val (connection, finalUrl) = openConnectionWithManualRedirects(
            initialUrl = initialUrl,
            detectedAbi = detectedAbi
        )
        try {
            val contentLength = connection.contentLength.toLong().coerceAtLeast(0L)
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var downloaded = 0L

            connection.inputStream.use { input ->
                FileOutputStream(partFile, false).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        onBytesProgress?.invoke(downloaded, contentLength)
                    }
                }
            }

            if (downloaded == 0L) {
                partFile.delete()
                throw RuntimeDownloadException(
                    httpCode = 200,
                    attemptedUrl = finalUrl,
                    detectedAbi = detectedAbi,
                    message = "Downloaded 0 bytes from $finalUrl (ABI=$detectedAbi)"
                )
            }

            if (destination.exists()) destination.delete()
            if (!partFile.renameTo(destination)) {
                partFile.copyTo(destination, overwrite = true)
                partFile.delete()
            }
            return destination
        } catch (io: IOException) {
            partFile.delete()
            if (io is RuntimeDownloadException) throw io
            throw RuntimeDownloadException(
                httpCode = runCatching { connection.responseCode }.getOrNull(),
                attemptedUrl = finalUrl,
                detectedAbi = detectedAbi,
                message = "Stream error at $finalUrl (ABI=$detectedAbi): ${io.message}",
                cause = io
            )
        } finally {
            connection.disconnect()
        }
    }

    fun openConnectionWithManualRedirects(
        initialUrl: String,
        detectedAbi: String,
        acceptHeader: String? = null,
        maxRedirects: Int = MAX_REDIRECTS
    ): Pair<HttpURLConnection, String> {
        var currentUrl = initialUrl
        for (hop in 0..maxRedirects) {
            val conn = try {
                (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    useCaches = false
                    setRequestProperty("User-Agent", USER_AGENT)
                    if (!acceptHeader.isNullOrBlank()) {
                        setRequestProperty("Accept", acceptHeader)
                    }
                }
            } catch (e: IOException) {
                throw RuntimeDownloadException(
                    httpCode = null,
                    attemptedUrl = currentUrl,
                    detectedAbi = detectedAbi,
                    message = "Connection error for $currentUrl (ABI=$detectedAbi): ${e.message}",
                    cause = e
                )
            }

            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                conn.disconnect()
                throw RuntimeDownloadException(
                    httpCode = null,
                    attemptedUrl = currentUrl,
                    detectedAbi = detectedAbi,
                    message = "Network failure contacting $currentUrl (ABI=$detectedAbi): ${e.message}",
                    cause = e
                )
            }

            if (code in REDIRECT_CODES) {
                val location = conn.getHeaderField("Location")?.trim().orEmpty()
                conn.disconnect()
                if (location.isBlank()) {
                    throw RuntimeDownloadException(
                        httpCode = code,
                        attemptedUrl = currentUrl,
                        detectedAbi = detectedAbi,
                        message = "HTTP $code redirect missing Location header at $currentUrl"
                    )
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                continue
            }

            if (code !in 200..299) {
                val errSnippet = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(200)
                }.getOrNull().orEmpty()
                conn.disconnect()
                val detail = if (errSnippet.isNotBlank()) " ($errSnippet)" else ""
                throw RuntimeDownloadException(
                    httpCode = code,
                    attemptedUrl = currentUrl,
                    detectedAbi = detectedAbi,
                    message = "HTTP $code from $currentUrl (ABI=$detectedAbi)$detail"
                )
            }

            return conn to currentUrl
        }

        throw RuntimeDownloadException(
            httpCode = 310,
            attemptedUrl = currentUrl,
            detectedAbi = detectedAbi,
            message = "Exceeded $maxRedirects HTTP redirects reaching $currentUrl"
        )
    }

    private fun matchRuntimeAsset(
        releases: List<GitHubReleaseDto>,
        runtime: JvmRuntime,
        archToken: String,
        androidAbi: String,
        primaryAbi: String,
        isFallback: Boolean
    ): RuntimeArchiveDescriptor? {
        val exact = findAssetInReleases(releases, runtime, archToken, androidAbi)
        if (exact != null) return exact.copy(isFallback = isFallback)

        if (is32BitAbi(primaryAbi) && runtime != JvmRuntime.JAVA_8) {
            val jre8 = findAssetInReleases(releases, JvmRuntime.JAVA_8, archToken, androidAbi)
            if (jre8 != null) {
                return jre8.copy(
                    isFallback = isFallback,
                    isUnsupportedOn32Bit = true,
                    fallbackRuntime = JvmRuntime.JAVA_8,
                    compatibilityNotice = "32-bit device ($androidAbi) detected: ${runtime.displayName} requires 64-bit. Using Java 8."
                )
            }
        }
        return null
    }

    fun parseRuntimeAssetFromJson(
        releasesJson: String,
        runtime: JvmRuntime,
        primaryAbi: String = detectPrimaryAbi()
    ): RuntimeArchiveDescriptor? {
        val releases = releaseListAdapter.fromJson(releasesJson) ?: return null
        val archToken = mapAbiToOpenJdkArch(primaryAbi)
        val abiFolder = mapAbiToAndroidFolder(primaryAbi)
        return findAssetInReleases(releases, runtime, archToken, abiFolder)
    }

    fun parsePojavBundleFromJson(
        releaseJson: String,
        primaryAbi: String = detectPrimaryAbi()
    ): PojavNativesDescriptor? {
        val release = singleReleaseAdapter.fromJson(releaseJson) ?: return null
        return parsePojavBundleAsset(release, mapAbiToAndroidFolder(primaryAbi))
    }

    private fun findAssetInReleases(
        releases: List<GitHubReleaseDto>,
        runtime: JvmRuntime,
        archToken: String,
        androidAbi: String
    ): RuntimeArchiveDescriptor? {
        val major = runtime.majorVersion
        for (release in releases) {
            if (release.draft) continue
            for (asset in release.assets) {
                val url = asset.browserDownloadUrl
                if (url.isBlank()) continue
                val lower = asset.name.lowercase()
                if (!(lower.endsWith(".tar.xz") || lower.endsWith(".zip"))) continue
                if (isDesktopNonAndroidBinary(lower)) continue

                if (matchesRuntimeMajor(lower, release.tagName.lowercase(), major) &&
                    matchesArchToken(lower, archToken, androidAbi)
                ) {
                    return RuntimeArchiveDescriptor(
                        runtime = runtime,
                        abi = androidAbi,
                        fileName = asset.name,
                        downloadUrl = url,
                        expectedSize = asset.size
                    )
                }
            }
        }
        return null
    }

    private fun parsePojavBundleAsset(release: GitHubReleaseDto, androidAbi: String): PojavNativesDescriptor? {
        var universalMatch: PojavNativesDescriptor? = null
        val abiLower = androidAbi.lowercase()
        val archToken = mapAbiToOpenJdkArch(androidAbi).lowercase()
        for (asset in release.assets) {
            val url = asset.browserDownloadUrl
            if (url.isBlank()) continue
            val lower = asset.name.lowercase()
            if (lower.endsWith(".apk") || lower.endsWith(".zip")) {
                if (isDesktopNonAndroidBinary(lower)) continue
                val desc = PojavNativesDescriptor(
                    abi = androidAbi,
                    assetName = asset.name,
                    downloadUrl = url,
                    expectedSize = asset.size
                )
                if (lower.contains(abiLower) || matchesArchToken(lower, archToken, androidAbi)) {
                    return desc
                }
                if (lower.contains("universal") || lower.contains("pojav") || universalMatch == null) {
                    universalMatch = desc
                }
            }
        }
        return universalMatch
    }

    private fun matchesRuntimeMajor(lowerAssetName: String, lowerTag: String, major: Int): Boolean =
        when (major) {
            8 -> lowerAssetName.startsWith("jre8-") || lowerAssetName.contains("jre8") ||
                lowerAssetName.contains("jre-8") || lowerAssetName.contains("java8") ||
                (lowerTag.contains("jre8") && !lowerAssetName.contains("17") && !lowerAssetName.contains("21"))
            17 -> lowerAssetName.startsWith("jre17-") || lowerAssetName.contains("jre17") ||
                lowerAssetName.contains("jre-17") || lowerAssetName.contains("java17") ||
                (lowerTag.contains("jre17") && !lowerAssetName.contains("21"))
            21 -> lowerAssetName.startsWith("jre21-") || lowerAssetName.contains("jre21") ||
                lowerAssetName.contains("jre-21") || lowerAssetName.contains("java21") ||
                lowerTag.contains("jre21")
            else -> lowerAssetName.contains("jre$major") || lowerAssetName.contains("java$major")
        }

    private fun isDesktopNonAndroidBinary(lowerName: String): Boolean =
        lowerName.contains("windows") || lowerName.contains("win32") || lowerName.contains("win64") ||
            lowerName.contains("macos") || lowerName.contains("darwin") || lowerName.contains("osx") ||
            lowerName.contains("adoptium") || lowerName.contains("temurin") ||
            lowerName.contains("linux-x64") || lowerName.contains("linux-aarch64") ||
            lowerName.endsWith(".sha256") || lowerName.endsWith(".sha1") || lowerName.endsWith(".sig")

    private fun matchesArchToken(assetName: String, archToken: String, androidAbi: String = ""): Boolean {
        val lower = assetName.lowercase()
        val abiLower = androidAbi.lowercase()
        if (abiLower.isNotBlank() && lower.contains(abiLower)) {
            if (archToken == "arm32" && (lower.contains("arm64") || lower.contains("aarch64"))) return false
            if (archToken == "x86" && lower.contains("x86_64")) return false
            return true
        }
        return when (archToken) {
            "arm64" -> lower.contains("arm64") || lower.contains("aarch64")
            "arm32", "arm" -> (lower.contains("arm32") || lower.contains("armeabi") ||
                lower.contains("-arm-") || lower.contains("-arm.") || lower.contains("_arm")) &&
                !lower.contains("arm64") && !lower.contains("aarch64")
            "x86_64" -> lower.contains("x86_64") || lower.contains("amd64") || lower.contains("x64")
            "x86" -> (lower.contains("-x86-") || lower.contains("-x86.") || lower.contains("_x86") ||
                lower.contains("i386") || lower.contains("i686")) && !lower.contains("x86_64")
            else -> lower.contains(archToken)
        }
    }

    private fun publishProgress(state: DownloadProgress, callback: ((DownloadProgress) -> Unit)?) {
        _progress.value = state
        callback?.invoke(state)
    }

    companion object {
        const val OPENJDK_RELEASES_API =
            "https://api.github.com/repos/PojavLauncherTeam/android-openjdk-build-multiarch/releases"
        const val POJAV_RELEASES_API =
            "https://api.github.com/repos/PojavLauncherTeam/PojavLauncher/releases"
        const val POJAV_LATEST_RELEASE_API =
            "https://api.github.com/repos/PojavLauncherTeam/PojavLauncher/releases/latest"
        const val FCL_RUNTIME_RELEASES_API =
            "https://api.github.com/repos/FoldCraftLauncher/FCL-Runtime/releases"

        const val USER_AGENT = "kngoLauncher-v3"
        const val LWJGL_WRAPPER_JAR_NAME = "lwjgl.jar"

        val REQUIRED_SO_LIBS = listOf(
            "libgl4es_114.so",
            "liblwjgl.so",
            "liblwjgl_opengl.so",
            "liblwjgl_stb.so",
            "libopenal.so",
            "libawt_xawt.so"
        )

        val REQUIRED_COMPONENT_LIBS = listOf(
            "libgl4es_114.so",
            "liblwjgl.so",
            "liblwjgl_opengl.so",
            "liblwjgl_stb.so",
            "libopenal.so",
            "libawt_xawt.so",
            "libpojavexec.so"
        )

        val ALL_EXTRACTABLE_SO_LIBS = REQUIRED_COMPONENT_LIBS.toSet()

        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 25_000
        private const val MAX_REDIRECTS = 8
        private const val STREAM_BUFFER_BYTES = 16 * 1024
        private const val PROGRESS_THROTTLE_MS = 80L
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        fun mapAbiToAndroidFolder(abi: String): String {
            val lower = abi.lowercase()
            return when {
                lower.contains("arm64") || lower.contains("aarch64") -> "arm64-v8a"
                lower.contains("armeabi") || lower == "arm" || lower.contains("arm32") -> "armeabi-v7a"
                lower.contains("x86_64") || lower.contains("amd64") -> "x86_64"
                lower.contains("x86") || lower.contains("i386") || lower.contains("i686") -> "x86"
                else -> "arm64-v8a"
            }
        }

        fun mapAbiToOpenJdkArch(abi: String): String {
            val lower = abi.lowercase()
            return when {
                lower.contains("arm64") || lower.contains("aarch64") -> "arm64"
                lower.contains("armeabi") || lower == "arm" || lower.contains("arm32") -> "arm32"
                lower.contains("x86_64") || lower.contains("amd64") -> "x86_64"
                lower.contains("x86") || lower.contains("i386") || lower.contains("i686") -> "x86"
                else -> "arm64"
            }
        }

        fun mapAbiToJreLibSubArch(abi: String): String {
            val lower = abi.lowercase()
            return when {
                lower.contains("arm64") || lower.contains("aarch64") -> "aarch64"
                lower.contains("armeabi") || lower == "arm" || lower.contains("arm32") -> "arm"
                lower.contains("x86_64") || lower.contains("amd64") -> "amd64"
                lower.contains("x86") || lower.contains("i386") || lower.contains("i686") -> "i386"
                else -> "aarch64"
            }
        }

        fun is32BitAbi(abi: String): Boolean {
            val folder = mapAbiToAndroidFolder(abi)
            return folder == "armeabi-v7a" || folder == "x86"
        }

        fun extractNativeComponentsFromBundle(
            bundleArchive: File,
            targetNativesDir: File,
            primaryAbi: String,
            supportedAbis: List<String> = emptyList()
        ): List<File> {
            if (!bundleArchive.exists()) {
                throw IOException("Pojav component archive not found: ${bundleArchive.absolutePath}")
            }
            targetNativesDir.mkdirs()
            val abiFolder = mapAbiToAndroidFolder(primaryAbi)
            val candidateAbis = buildList {
                add(abiFolder)
                supportedAbis.forEach { raw ->
                    val mapped = mapAbiToAndroidFolder(raw)
                    if (mapped !in this) add(mapped)
                }
            }

            for (candidate in candidateAbis) {
                val extracted = extractNativeEntriesFromZip(bundleArchive, targetNativesDir, candidate)
                if (extracted.isNotEmpty()) {
                    return extracted
                }
            }
            throw IOException(
                "No matching native .so components found for ABIs ${candidateAbis.joinToString()} in ${bundleArchive.name}"
            )
        }

        private fun extractNativeEntriesFromZip(
            archive: File,
            targetDir: File,
            abiFolder: String
        ): List<File> {
            val extracted = mutableListOf<File>()
            val abiPrefix = "lib/$abiFolder/"
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            val canonicalRoot = targetDir.canonicalPath
            val canonicalPrefix = if (canonicalRoot.endsWith(File.separator)) {
                canonicalRoot
            } else {
                canonicalRoot + File.separator
            }

            ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val entryName = entry.name.replace('\\', '/')
                    if (!entry.isDirectory) {
                        val baseName = entryName.substringAfterLast('/')
                        val isMatchingSo = entryName.endsWith(".so") &&
                            (entryName.startsWith(abiPrefix) || !entryName.contains("lib/")) &&
                            baseName in ALL_EXTRACTABLE_SO_LIBS
                        val isLwjglJar = entryName.endsWith(".jar") && (
                            baseName.equals(LWJGL_WRAPPER_JAR_NAME, ignoreCase = true) ||
                                baseName.equals("lwjgl-glfw-classes.jar", ignoreCase = true) ||
                                baseName.contains("lwjgl3-android", ignoreCase = true)
                            )

                        if (isMatchingSo || isLwjglJar) {
                            val destName = if (isLwjglJar) LWJGL_WRAPPER_JAR_NAME else baseName
                            val outFile = File(targetDir, destName)
                            if (!outFile.canonicalPath.startsWith(canonicalPrefix)) {
                                throw SecurityException("Blocked zip path traversal: $entryName")
                            }
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { out ->
                                while (true) {
                                    val read = zis.read(buffer)
                                    if (read == -1) break
                                    out.write(buffer, 0, read)
                                }
                            }
                            if (isMatchingSo) {
                                runCatching { outFile.setExecutable(true, false) }
                                runCatching { Os.chmod(outFile.absolutePath, 0b111_101_101) }
                            }
                            extracted.add(outFile)
                        }
                    }
                    zis.closeEntry()
                }
            }
            return extracted
        }
    }
}
