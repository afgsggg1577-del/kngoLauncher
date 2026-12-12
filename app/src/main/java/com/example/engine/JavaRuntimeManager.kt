package com.example.engine

import android.content.Context
import android.os.Build
import android.system.Os
import com.example.data.model.DownloadProgress
import com.example.data.model.JvmRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

data class NativeLoadResult(
    val allSucceeded: Boolean,
    val loadedLibraries: List<String>,
    val failedLibraries: Map<String, String>
) {
    fun formatErrors(): String = buildString {
        failedLibraries.forEach { (lib, err) ->
            appendLine(" • $lib -> $err")
        }
    }
}

data class RuntimePreFlightResult(
    val isReady: Boolean,
    val detectedPrimaryAbi: String,
    val supportedAbis: List<String>,
    val is32BitDevice: Boolean,
    val expectedRuntimeDir: File,
    val expectedNativesDir: File,
    val jvmLibFile: File?,
    val javaBinFile: File?,
    val gl4esLibFile: File?,
    val missingNativeLibs: List<String>,
    val jniBridgeLoaded: Boolean,
    val compatibilityNotice: String? = null,
    val missingItems: List<String>
) {
    fun formatReport(): String = buildString {
        appendLine("CPU Architecture: $detectedPrimaryAbi (32-bit: $is32BitDevice | SUPPORTED_ABIS: ${supportedAbis.joinToString()})")
        appendLine("Expected JRE Directory: ${expectedRuntimeDir.absolutePath}")
        appendLine("Expected Natives Directory: ${expectedNativesDir.absolutePath}")
        if (!compatibilityNotice.isNullOrBlank()) {
            appendLine()
            appendLine("Architecture Compatibility Notice:")
            appendLine(" • $compatibilityNotice")
        }
        appendLine()
        appendLine("Missing or Unavailable Components:")
        missingItems.forEach { item ->
            appendLine(" • $item")
        }
        appendLine()
        appendLine("Note: On preview emulators without bundled/fetched JRE & GL4ES binaries, Minecraft's JVM cannot start, but you can inspect latestlog.txt or test the Touch HUD safely.")
    }
}

/**
 * Manages automatic Java Runtime selection (JRE 8 / 17 / 21), CPU ABI detection,
 * Apache Commons Compress `.tar.xz` extraction, PojavLauncher native `.so` extraction
 * into `filesDir/natives/<arch>/`, dynamic `System.load()` initialization,
 * and pre-launch validation.
 */
class JavaRuntimeManager(private val context: Context) {

    fun runtimesRootDir(): File =
        File(context.filesDir, "runtimes").apply { mkdirs() }

    fun runtimeDir(runtime: JvmRuntime): File =
        File(runtimesRootDir(), runtime.directoryName)

    fun nativesDir(arch: String = detectDeviceArch()): File =
        File(context.filesDir, "natives/$arch").apply { mkdirs() }

    fun downloadsCacheDir(): File =
        File(context.filesDir, "runtime_cache").apply { mkdirs() }

    fun detectPrimaryAbi(): String =
        Build.SUPPORTED_ABIS?.firstOrNull() ?: "unknown"

    fun detectAllSupportedAbis(): List<String> =
        Build.SUPPORTED_ABIS?.toList().orEmpty()

    fun detectDeviceArch(): String =
        mapAbiToAndroidFolder(detectPrimaryAbi())

    fun mapAbiToAndroidFolder(abi: String = detectPrimaryAbi()): String {
        val lower = abi.lowercase()
        return when {
            lower.contains("arm64") || lower.contains("aarch64") -> "arm64-v8a"
            lower.contains("armeabi") || lower == "arm" || lower.contains("arm32") -> "armeabi-v7a"
            lower.contains("x86_64") || lower.contains("amd64") -> "x86_64"
            lower.contains("x86") || lower.contains("i386") || lower.contains("i686") -> "x86"
            else -> "arm64-v8a"
        }
    }

    fun mapAbiToOpenJdkArch(abi: String = detectPrimaryAbi()): String {
        val lower = abi.lowercase()
        return when {
            lower.contains("arm64") || lower.contains("aarch64") -> "arm64"
            lower.contains("armeabi") || lower == "arm" || lower.contains("arm32") -> "arm32"
            lower.contains("x86_64") || lower.contains("amd64") -> "x86_64"
            lower.contains("x86") || lower.contains("i386") || lower.contains("i686") -> "x86"
            else -> "arm64"
        }
    }

    fun is32BitDevice(): Boolean {
        val abis = detectAllSupportedAbis()
        if (abis.isEmpty()) return false
        val has64Bit = abis.any {
            val lower = it.lowercase()
            lower.contains("arm64") || lower.contains("aarch64") || lower.contains("x86_64") || lower.contains("amd64")
        }
        return !has64Bit
    }

    private fun jreSubArchFolder(): String {
        val primary = detectPrimaryAbi().lowercase()
        return when {
            primary.contains("arm64") || primary.contains("aarch64") -> "aarch64"
            primary.contains("armeabi") || primary == "arm" || primary.contains("arm32") -> "arm"
            primary.contains("x86_64") || primary.contains("amd64") -> "amd64"
            primary.contains("x86") || primary.contains("i386") || primary.contains("i686") -> "i386"
            else -> "aarch64"
        }
    }

    fun isRuntimeExtracted(runtime: JvmRuntime): Boolean {
        val dir = runtimeDir(runtime)
        if (!dir.exists() || !dir.isDirectory) return false
        val children = dir.listFiles()
        return children != null && children.isNotEmpty()
    }

    fun isRuntimeInstalled(runtime: JvmRuntime): Boolean =
        findJvmLibrary(runtime) != null || findJliLibrary(runtime) != null

    fun findJavaBinary(runtime: JvmRuntime): File? {
        val dir = runtimeDir(runtime)
        return listOf(File(dir, "bin/java"), File(dir, "jre/bin/java"))
            .firstOrNull { it.exists() && it.isFile }
    }

    fun findJliLibrary(runtime: JvmRuntime): File? {
        val dir = runtimeDir(runtime)
        val arch = jreSubArchFolder()
        return listOf(
            File(dir, "lib/jli/libjli.so"),
            File(dir, "lib/$arch/jli/libjli.so"),
            File(dir, "jre/lib/$arch/jli/libjli.so"),
            File(dir, "lib/libjli.so")
        ).firstOrNull { it.exists() && it.isFile }
    }

    fun expectedJvmLibraryPath(runtime: JvmRuntime): File {
        val dir = runtimeDir(runtime)
        val arch = jreSubArchFolder()
        return if (runtime == JvmRuntime.JAVA_8) {
            File(dir, "lib/$arch/server/libjvm.so")
        } else {
            File(dir, "lib/server/libjvm.so")
        }
    }

    fun findJvmLibrary(runtime: JvmRuntime): File? {
        val dir = runtimeDir(runtime)
        val arch = jreSubArchFolder()
        val direct = listOf(
            File(dir, "lib/server/libjvm.so"),
            File(dir, "lib/$arch/server/libjvm.so"),
            File(dir, "lib/$arch/client/libjvm.so"),
            File(dir, "jre/lib/$arch/server/libjvm.so"),
            File(dir, "jre/lib/server/libjvm.so")
        ).firstOrNull { it.exists() && it.isFile }
        if (direct != null) return direct
        if (!dir.exists()) return null
        return dir.walkTopDown()
            .maxDepth(5)
            .firstOrNull { it.isFile && it.name == "libjvm.so" }
    }

    fun expectedGl4esLibraryPath(rendererLibName: String = "libgl4es_114.so"): File {
        return File(nativesDir(), rendererLibName)
    }

    fun findNativeLibrary(libName: String): File? {
        val arch = detectDeviceArch()
        val extracted = File(nativesDir(arch), libName)
        if (extracted.exists() && extracted.isFile) return extracted
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val bundled = File(nativeDir, libName)
        if (bundled.exists() && bundled.isFile) return bundled
        return null
    }

    fun findGl4esLibrary(rendererLibName: String = "libgl4es_114.so"): File? {
        val arch = detectDeviceArch()
        val nativesFolder = nativesDir(arch)
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val filesRendererDir = File(context.filesDir, "renderer/$arch")
        val candidates = listOf(
            File(nativesFolder, rendererLibName),
            File(nativesFolder, "libgl4es_114.so"),
            File(nativesFolder, "libgl4es.so"),
            File(nativeDir, rendererLibName),
            File(nativeDir, "libgl4es_114.so"),
            File(nativeDir, "libgl4es.so"),
            File(filesRendererDir, rendererLibName),
            File(filesRendererDir, "libgl4es_114.so")
        )
        return candidates.firstOrNull { it.exists() && it.isFile }
    }

    fun findMissingPojavNatives(): List<String> =
        REQUIRED_POJAV_NATIVES.filter { libName -> findNativeLibrary(libName) == null }

    /**
     * Performs strict pre-launch verification before killing the launcher process:
     * checks extracted JRE directory, `bin/java`, `libjvm.so`, and all required
     * PojavLauncher graphics/LWJGL `.so` files inside `filesDir/natives/<arch>/`.
     */
    fun verifyPreLaunchEnvironment(
        runtime: JvmRuntime,
        rendererLibName: String = "libgl4es_114.so",
        jniLoaded: Boolean = JvmBridge.isNativeBridgeLoaded()
    ): RuntimePreFlightResult {
        val abis = detectAllSupportedAbis()
        val primaryAbi = detectDeviceArch()
        val is32Bit = is32BitDevice()
        val dir = runtimeDir(runtime)
        val nativesFolder = nativesDir(primaryAbi)
        val jvmLib = findJvmLibrary(runtime)
        val javaBin = findJavaBinary(runtime)
        val gl4esLib = findGl4esLibrary(rendererLibName)
        val missingNatives = findMissingPojavNatives()
        val missing = mutableListOf<String>()

        val compatibilityNotice = if (is32Bit && runtime != JvmRuntime.JAVA_8) {
            "32-bit device ($primaryAbi) detected: ${runtime.displayName} is only supported on 64-bit architectures (arm64-v8a / x86_64). Please select Minecraft 1.16.5 or older using Java 8."
        } else {
            null
        }
        if (compatibilityNotice != null) {
            missing.add(compatibilityNotice)
        }
        if (!isRuntimeExtracted(runtime)) {
            missing.add("Extracted ${runtime.displayName} directory missing: ${dir.absolutePath}")
        }
        if (javaBin == null) {
            missing.add("bin/java missing inside ${dir.absolutePath}")
        }
        if (jvmLib == null) {
            missing.add("libjvm.so missing for $primaryAbi (expected: ${expectedJvmLibraryPath(runtime).absolutePath})")
        }
        if (gl4esLib == null) {
            missing.add("$rendererLibName missing for $primaryAbi (expected: ${expectedGl4esLibraryPath(rendererLibName).absolutePath})")
        }
        missingNatives.forEach { libName ->
            val expectedPath = File(nativesFolder, libName).absolutePath
            if (!missing.any { it.contains(libName) }) {
                missing.add("Native library $libName missing for $primaryAbi (expected: $expectedPath)")
            }
        }
        if (!jniLoaded) {
            missing.add("JNI bridge liblitecraft_jni.so not loaded for $primaryAbi (nativeDir: ${context.applicationInfo.nativeLibraryDir})")
        }

        return RuntimePreFlightResult(
            isReady = missing.isEmpty(),
            detectedPrimaryAbi = primaryAbi,
            supportedAbis = abis,
            is32BitDevice = is32Bit,
            expectedRuntimeDir = dir,
            expectedNativesDir = nativesFolder,
            jvmLibFile = jvmLib,
            javaBinFile = javaBin,
            gl4esLibFile = gl4esLib,
            missingNativeLibs = missingNatives,
            jniBridgeLoaded = jniLoaded,
            compatibilityNotice = compatibilityNotice,
            missingItems = missing
        )
    }

    /**
     * Checks whether the required JRE and PojavLauncher native `.so` libraries exist locally.
     * If missing, resolves URLs via [PojavRuntimeFetcher] (Pojav + FCL-Runtime fallback),
     * downloads archives via manual-redirect `HttpURLConnection`, extracts `.tar.xz` / `.zip`,
     * extracts `.so` files to `filesDir/natives/<arch>/`, and assigns executable permissions.
     */
    suspend fun ensureRuntimeAndNativesInstalled(
        runtime: JvmRuntime,
        httpClient: OkHttpClient,
        assetDownloader: AssetDownloader,
        onProgress: ((DownloadProgress) -> Unit)? = null
    ): Result<RuntimePreFlightResult> = withContext(Dispatchers.IO) {
        runCatching {
            val fetcher = PojavRuntimeFetcher(httpClient)
            val cacheDir = downloadsCacheDir()
            val primaryAbi = detectPrimaryAbi()
            val archFolder = detectDeviceArch()

            val needsJre = !isRuntimeExtracted(runtime) || findJvmLibrary(runtime) == null || findJavaBinary(runtime) == null
            val missingNatives = findMissingPojavNatives()

            if (needsJre || missingNatives.isNotEmpty()) {
                val initStatus = DownloadProgress(
                    isDownloading = true,
                    currentFileName = runtime.directoryName,
                    completedFiles = 0,
                    totalFiles = (if (needsJre) 1 else 0) + (if (missingNatives.isNotEmpty()) 1 else 0),
                    statusMessage = "Resolving Android Runtime & GL4ES ($archFolder)..."
                )
                onProgress?.invoke(initStatus)
            }

            var resolvedCompatibilityNotice: String? = null
            if (needsJre) {
                val jreDesc = fetcher.resolveJreArchive(runtime, primaryAbi)
                val targetRuntime = jreDesc.fallbackRuntime ?: runtime
                if (jreDesc.isUnsupportedOn32Bit && !jreDesc.compatibilityNotice.isNullOrBlank()) {
                    resolvedCompatibilityNotice = jreDesc.compatibilityNotice
                }
                val archiveFile = File(cacheDir, jreDesc.fileName)
                val phaseLabel = if (jreDesc.isUnsupportedOn32Bit) {
                    "32-bit fallback: Fetching Java 8 ($archFolder)..."
                } else {
                    "Fetching ${targetRuntime.displayName} ($archFolder)..."
                }
                var lastEmit = 0L
                val startTime = System.currentTimeMillis()
                fetcher.downloadFileWithManualRedirects(
                    initialUrl = jreDesc.downloadUrl,
                    destination = archiveFile,
                    detectedAbi = archFolder
                ) { downloaded, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastEmit >= 100L || (total > 0L && downloaded >= total)) {
                        lastEmit = now
                        val elapsed = ((now - startTime) / 1000.0).coerceAtLeast(0.25)
                        val speed = (downloaded / elapsed).toLong()
                        assetDownloader.publishStatus(
                            DownloadProgress(
                                isDownloading = true,
                                currentFileName = jreDesc.fileName,
                                completedFiles = 0,
                                totalFiles = 2,
                                downloadedBytes = downloaded,
                                totalBytes = total.coerceAtLeast(jreDesc.expectedSize).coerceAtLeast(downloaded),
                                speedBytesPerSec = speed,
                                statusMessage = phaseLabel
                            ),
                            onProgress
                        )
                    }
                }

                onProgress?.invoke(
                    DownloadProgress(
                        isDownloading = true,
                        currentFileName = jreDesc.fileName,
                        completedFiles = 1,
                        totalFiles = 2,
                        statusMessage = "Extracting ${targetRuntime.displayName}..."
                    )
                )
                installRuntimeArchive(archiveFile, targetRuntime).getOrThrow()
                archiveFile.delete()
            }

            if (missingNatives.isNotEmpty()) {
                val nativesDesc = fetcher.resolvePojavNativesBundle(primaryAbi)
                val bundleFile = File(cacheDir, nativesDesc.assetName)
                var lastEmit = 0L
                val startTime = System.currentTimeMillis()
                fetcher.downloadFileWithManualRedirects(
                    initialUrl = nativesDesc.downloadUrl,
                    destination = bundleFile,
                    detectedAbi = archFolder
                ) { downloaded, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastEmit >= 100L || (total > 0L && downloaded >= total)) {
                        lastEmit = now
                        val elapsed = ((now - startTime) / 1000.0).coerceAtLeast(0.25)
                        val speed = (downloaded / elapsed).toLong()
                        assetDownloader.publishStatus(
                            DownloadProgress(
                                isDownloading = true,
                                currentFileName = nativesDesc.assetName,
                                completedFiles = 1,
                                totalFiles = 2,
                                downloadedBytes = downloaded,
                                totalBytes = total.coerceAtLeast(nativesDesc.expectedSize).coerceAtLeast(downloaded),
                                speedBytesPerSec = speed,
                                statusMessage = "Fetching GL4ES & LWJGL natives ($archFolder)..."
                            ),
                            onProgress
                        )
                    }
                }

                onProgress?.invoke(
                    DownloadProgress(
                        isDownloading = true,
                        currentFileName = "libgl4es_114.so",
                        completedFiles = 2,
                        totalFiles = 2,
                        statusMessage = "Extracting GL4ES & LWJGL natives ($archFolder)..."
                    )
                )
                extractPojavNativesFromBundle(bundleFile, archFolder)
                bundleFile.delete()
            }

            val finalPreflight = verifyPreLaunchEnvironment(runtime = runtime)
            if (!resolvedCompatibilityNotice.isNullOrBlank()) {
                finalPreflight.copy(
                    compatibilityNotice = resolvedCompatibilityNotice,
                    missingItems = listOf(resolvedCompatibilityNotice) + finalPreflight.missingItems.filterNot { it == resolvedCompatibilityNotice }
                )
            } else {
                finalPreflight
            }
        }
    }

    /**
     * Extracts `libgl4es_114.so`, `liblwjgl.so`, `liblwjgl_opengl.so`, `libopenal.so`, and
     * `libpojavexec.so` from a downloaded PojavLauncher `.apk` or `.zip` archive into
     * `filesDir/natives/<arch>/` and sets executable permissions on each `.so`.
     */
    fun extractPojavNativesFromBundle(
        bundleArchive: File,
        targetAbi: String = detectDeviceArch()
    ): List<File> {
        if (!bundleArchive.exists()) {
            throw IOException("PojavLauncher native bundle not found: ${bundleArchive.absolutePath}")
        }
        val destDir = nativesDir(targetAbi)
        val canonicalRoot = destDir.canonicalPath
        val candidateAbis = buildList {
            add(targetAbi)
            detectAllSupportedAbis().forEach { abi ->
                val mapped = mapAbiToAndroidFolder(abi)
                if (mapped !in this) add(mapped)
            }
        }

        for (candidateAbi in candidateAbis) {
            val extracted = extractNativesForSingleAbi(bundleArchive, destDir, canonicalRoot, candidateAbi)
            if (extracted.isNotEmpty()) {
                return extracted
            }
        }

        throw IOException(
            "No matching PojavLauncher native .so libraries found for ABIs ${candidateAbis.joinToString()} inside ${bundleArchive.name}"
        )
    }

    private fun extractNativesForSingleAbi(
        bundleArchive: File,
        destDir: File,
        canonicalRoot: String,
        abiFolder: String
    ): List<File> {
        val extracted = mutableListOf<File>()
        val abiPrefix = "lib/$abiFolder/"
        val buffer = ByteArray(16 * 1024)

        val canonicalPrefix = if (canonicalRoot.endsWith(File.separator)) {
            canonicalRoot
        } else {
            canonicalRoot + File.separator
        }
        ZipInputStream(BufferedInputStream(FileInputStream(bundleArchive))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val entryName = entry.name.replace('\\', '/')
                if (!entry.isDirectory && entryName.endsWith(".so")) {
                    val fileName = entryName.substringAfterLast('/')
                    val matchesAbi = entryName.startsWith(abiPrefix) || !entryName.contains("lib/")
                    if (matchesAbi && fileName in REQUIRED_POJAV_NATIVES) {
                        val outFile = File(destDir, fileName)
                        if (!outFile.canonicalPath.startsWith(canonicalPrefix)) {
                            throw SecurityException("Blocked native lib traversal: $entryName")
                        }
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                val n = zis.read(buffer)
                                if (n == -1) break
                                out.write(buffer, 0, n)
                            }
                        }
                        markFileExecutable(outFile)
                        extracted.add(outFile)
                    }
                }
                zis.closeEntry()
            }
        }
        return extracted
    }

    /**
     * Validates extracted native graphics & LWJGL libraries (ELF header, permissions,
     * and safe C++ `dlopen` for non-HotSpot-JNI renderer/audio libraries) without calling
     * ART `System.load()` on HotSpot JNI libraries such as `libpojavexec.so` or `liblwjgl*.so`
     * whose `JNI_OnLoad` expects `org.lwjgl.glfw.CallbackBridge` inside HotSpot.
     */
    fun loadNativesDynamically(
        rendererLibName: String = "libgl4es_114.so",
        onLog: ((String) -> Unit)? = null
    ): NativeLoadResult {
        val loaded = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()

        val libsToVerify = LinkedHashSet<String>().apply {
            addAll(REQUIRED_POJAV_NATIVES)
            if (rendererLibName.endsWith(".so")) {
                add(rendererLibName)
            }
        }

        libsToVerify.forEach { libName ->
            val file = findNativeLibrary(libName)
            if (file == null || !file.exists()) {
                val err = "Missing native library $libName in ${nativesDir().absolutePath}"
                failed[libName] = err
                onLog?.invoke("[NativeCheck/MISSING] $err")
                return@forEach
            }
            if (!isValidElfBinary(file)) {
                val err = "Corrupted or invalid ELF binary: ${file.absolutePath}"
                failed[libName] = err
                onLog?.invoke("[NativeCheck/INVALID] $err")
                return@forEach
            }
            markFileExecutable(file)

            // Only dlopen pure C/GLES/Audio libs in ART process; HotSpot/LWJGL JNI libs
            // (libpojavexec.so, liblwjgl.so, liblwjgl_opengl.so) are resolved by HotSpot via LD_LIBRARY_PATH.
            if (libName !in HOTSPOT_JNI_LIBS) {
                val dlErr = JvmBridge.safeVerifyDlopen(file.absolutePath)
                if (!dlErr.isNullOrBlank()) {
                    failed[libName] = "dlopen error: $dlErr"
                    onLog?.invoke("[NativeCheck/FAIL] ${file.absolutePath} -> $dlErr")
                    return@forEach
                }
            }
            loaded.add(file.absolutePath)
            onLog?.invoke("[NativeCheck/OK] ${file.absolutePath}")
        }

        return NativeLoadResult(
            allSucceeded = failed.isEmpty(),
            loadedLibraries = loaded,
            failedLibraries = failed
        )
    }

    fun isValidElfBinary(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 64L) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val magic = ByteArray(4)
                val read = fis.read(magic)
                read == 4 &&
                    magic[0] == 0x7F.toByte() &&
                    magic[1] == 'E'.code.toByte() &&
                    magic[2] == 'L'.code.toByte() &&
                    magic[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)
    }

    /**
     * Extracts a downloaded or bundled JRE archive (`.zip`, `.tar.gz`, or `.tar.xz`)
     * into `filesDir/runtimes/<runtime>` and sets executable permissions on `bin/java` and `.so` files.
     */
    suspend fun installRuntimeArchive(
        archiveFile: File,
        runtime: JvmRuntime
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            if (!archiveFile.exists()) {
                throw IOException("Runtime archive not found: ${archiveFile.absolutePath}")
            }
            val targetDir = runtimeDir(runtime).apply { mkdirs() }
            val name = archiveFile.name.lowercase()
            when {
                name.endsWith(".zip") -> extractZip(archiveFile, targetDir)
                name.endsWith(".tar.gz") || name.endsWith(".tgz") -> extractTarGz(archiveFile, targetDir)
                name.endsWith(".tar.xz") || name.endsWith(".txz") -> extractTarXz(archiveFile, targetDir)
                else -> throw IOException("Unsupported runtime archive format: ${archiveFile.name}")
            }
            applyExecutablePermissions(targetDir)
            targetDir
        }
    }

    private fun extractZip(archive: File, targetDir: File) {
        val canonicalRoot = targetDir.canonicalPath
        val canonicalPrefix = if (canonicalRoot.endsWith(File.separator)) {
            canonicalRoot
        } else {
            canonicalRoot + File.separator
        }
        val buffer = ByteArray(16 * 1024)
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

    private fun extractTarGz(archive: File, targetDir: File) {
        GZIPInputStream(BufferedInputStream(FileInputStream(archive))).use { gis ->
            extractTarInputStream(gis, targetDir)
        }
    }

    /**
     * Pure-JVM `.tar.xz` extraction via Apache Commons Compress `TarArchiveInputStream` +
     * `XZInputStream` — no dependency on OS `tar` binary.
     */
    fun extractTarXz(archive: File, targetDir: File) {
        BufferedInputStream(FileInputStream(archive)).use { fis ->
            XZInputStream(fis).use { xzis ->
                extractTarInputStream(xzis, targetDir)
            }
        }
    }

    private fun extractTarInputStream(input: InputStream, targetDir: File) {
        targetDir.mkdirs()
        val canonicalRoot = targetDir.canonicalPath
        val canonicalPrefix = if (canonicalRoot.endsWith(File.separator)) {
            canonicalRoot
        } else {
            canonicalRoot + File.separator
        }
        val buffer = ByteArray(16 * 1024)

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
                    entry.isDirectory -> {
                        outFile.mkdirs()
                    }
                    entry.isSymbolicLink -> {
                        if (entry.linkName.isNotBlank()) {
                            outFile.parentFile?.mkdirs()
                            if (outFile.exists()) outFile.delete()
                            runCatching {
                                Os.symlink(entry.linkName, outFile.absolutePath)
                            }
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
                            markFileExecutable(outFile)
                        }
                    }
                }
            }
        }
    }

    fun applyExecutablePermissions(rootDir: File) {
        rootDir.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            val path = file.absolutePath
            val needsExec = path.contains("/bin/") || file.name.endsWith(".so") || file.name == "java"
            if (needsExec) {
                markFileExecutable(file)
            }
        }
    }

    private fun markFileExecutable(file: File) {
        runCatching {
            file.setExecutable(true, false)
        }
        runCatching {
            Os.chmod(file.absolutePath, 0b111_101_101)
        }
    }

    companion object {
        val REQUIRED_POJAV_NATIVES = listOf(
            "libgl4es_114.so",
            "liblwjgl.so",
            "liblwjgl_opengl.so",
            "libopenal.so",
            "libpojavexec.so"
        )

        val HOTSPOT_JNI_LIBS = setOf(
            "libpojavexec.so",
            "liblwjgl.so",
            "liblwjgl_opengl.so"
        )

        private val SNAPSHOT_REGEX = Regex("^(\\d{2})w\\d{2}[a-z].*$")

        /**
         * Single shared helper used across VersionAdapter, Active Instance card, and VersionInstaller
         * so displayed JRE badges and launched JRE runtimes always match:
         * - 1.20.5+, 1.21.x, 26.x, modern snapshots, or manifestJavaMajor >= 21 -> JRE 21
         * - 1.17 .. 1.20.4 or manifestJavaMajor == 16 / 17 -> JRE 17
         * - 1.16.5 and older (including Beta / Alpha / Classic) -> JRE 8
         */
        fun getRequiredJavaVersion(versionId: String, manifestJavaMajor: Int? = null): Int {
            if (manifestJavaMajor != null) {
                return when {
                    manifestJavaMajor >= 21 -> 21
                    manifestJavaMajor >= 16 -> 17
                    else -> 8
                }
            }

            val lower = versionId.trim().lowercase()
            if (lower.isEmpty()) return 21

            if (lower.startsWith("b1.") ||
                lower.startsWith("a1.") ||
                lower.startsWith("c0.") ||
                lower.startsWith("rd-") ||
                lower.startsWith("inf-") ||
                lower.startsWith("in-")
            ) {
                return 8
            }

            SNAPSHOT_REGEX.matchEntire(lower)?.let { match ->
                val yy = match.groupValues[1].toIntOrNull() ?: 25
                return when {
                    yy >= 24 -> 21
                    yy >= 21 -> 17
                    else -> 8
                }
            }

            val parts = lower.split(".")
            val major = parts.getOrNull(0)?.takeWhile { it.isDigit() }?.toIntOrNull()
            val minor = parts.getOrNull(1)?.takeWhile { it.isDigit() }?.toIntOrNull()
            val patch = parts.getOrNull(2)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0

            return when {
                major == null -> 21
                major >= 2 -> 21 // Covers 26.x, 27.x, and new year-based releases/snapshots
                major == 0 -> 8
                minor == null -> 21
                minor >= 21 -> 21
                minor == 20 && patch >= 5 -> 21
                minor >= 17 -> 17
                else -> 8
            }
        }

        fun selectRuntimeForVersion(
            versionId: String,
            versionType: String,
            manifestJavaMajor: Int?
        ): JvmRuntime {
            if (manifestJavaMajor == null && (versionType == "old_beta" || versionType == "old_alpha")) {
                return JvmRuntime.JAVA_8
            }
            return when (getRequiredJavaVersion(versionId, manifestJavaMajor)) {
                21 -> JvmRuntime.JAVA_21
                17 -> JvmRuntime.JAVA_17
                else -> JvmRuntime.JAVA_8
            }
        }
    }
}

