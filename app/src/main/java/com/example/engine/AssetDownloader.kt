package com.example.engine

import com.example.data.model.DownloadProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class DownloadEntry(
    val url: String,
    val destination: File,
    val expectedSha1: String? = null,
    val expectedSize: Long = 0L,
    val label: String = destination.name
)

/**
 * Multi-threaded downloader using Kotlin Coroutines + OkHttp.
 * - Fixed worker pool (max 4 concurrent downloads) iterates an atomic cursor so thousands of
 *   Minecraft asset files never spawn thousands of queued coroutine/Deferred objects on 1GB–4GB RAM devices.
 * - Fixed 16KB copy buffer avoids heap allocation spikes.
 * - Verifies SHA-1 hashes of existing files to skip already-verified assets.
 * - Supports resuming interrupted downloads via `.part` files and HTTP Range requests.
 */
class AssetDownloader(
    private val httpClient: OkHttpClient,
    private val maxConcurrentDownloads: Int = DEFAULT_MAX_CONCURRENCY
) {
    private val _progress = MutableStateFlow(DownloadProgress())
    val progress: StateFlow<DownloadProgress> = _progress.asStateFlow()

    suspend fun downloadAll(
        entries: List<DownloadEntry>,
        phaseLabel: String,
        onProgress: ((DownloadProgress) -> Unit)? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val uniqueEntries = entries.distinctBy { it.destination.canonicalPath }
            if (uniqueEntries.isEmpty()) {
                val done = DownloadProgress(
                    isDownloading = false,
                    completedFiles = 1,
                    totalFiles = 1,
                    downloadedBytes = 1L,
                    totalBytes = 1L,
                    statusMessage = "$phaseLabel (up to date)"
                )
                emitProgress(done, onProgress)
                return@runCatching
            }

            val totalBytes = uniqueEntries.sumOf { it.expectedSize.coerceAtLeast(0L) }
            val nextIndex = AtomicInteger(0)
            val completedFiles = AtomicInteger(0)
            val downloadedBytes = AtomicLong(0L)
            val lastUiEmitMs = AtomicLong(0L)
            val startTimeMs = System.currentTimeMillis()
            val workerCount = maxConcurrentDownloads.coerceIn(1, DEFAULT_MAX_CONCURRENCY)
                .coerceAtMost(uniqueEntries.size)

            emitProgress(
                DownloadProgress(
                    isDownloading = true,
                    currentFileName = uniqueEntries.first().label,
                    completedFiles = 0,
                    totalFiles = uniqueEntries.size,
                    downloadedBytes = 0L,
                    totalBytes = totalBytes,
                    statusMessage = phaseLabel
                ),
                onProgress
            )

            coroutineScope {
                repeat(workerCount) {
                    launch(Dispatchers.IO) {
                        while (true) {
                            val idx = nextIndex.getAndIncrement()
                            if (idx >= uniqueEntries.size) break
                            val entry = uniqueEntries[idx]

                            if (verifyExistingFile(entry)) {
                                val existingLen = entry.destination.length()
                                val bytesNow = downloadedBytes.addAndGet(existingLen)
                                val doneNow = completedFiles.incrementAndGet()
                                maybeEmitProgress(
                                    lastUiEmitMs = lastUiEmitMs,
                                    force = doneNow == uniqueEntries.size,
                                    state = DownloadProgress(
                                        isDownloading = true,
                                        currentFileName = entry.label,
                                        completedFiles = doneNow,
                                        totalFiles = uniqueEntries.size,
                                        downloadedBytes = bytesNow,
                                        totalBytes = totalBytes.coerceAtLeast(bytesNow),
                                        speedBytesPerSec = computeSpeed(bytesNow, startTimeMs),
                                        statusMessage = phaseLabel
                                    ),
                                    callback = onProgress
                                )
                            } else {
                                val alreadyPartBytes = preparePartOffset(entry)
                                if (alreadyPartBytes > 0L) {
                                    downloadedBytes.addAndGet(alreadyPartBytes)
                                }
                                downloadWithResumeAndSha1(entry) { deltaBytes ->
                                    val bytesNow = downloadedBytes.addAndGet(deltaBytes)
                                    maybeEmitProgress(
                                        lastUiEmitMs = lastUiEmitMs,
                                        force = false,
                                        state = DownloadProgress(
                                            isDownloading = true,
                                            currentFileName = entry.label,
                                            completedFiles = completedFiles.get(),
                                            totalFiles = uniqueEntries.size,
                                            downloadedBytes = bytesNow,
                                            totalBytes = totalBytes.coerceAtLeast(bytesNow),
                                            speedBytesPerSec = computeSpeed(bytesNow, startTimeMs),
                                            statusMessage = phaseLabel
                                        ),
                                        callback = onProgress
                                    )
                                }
                                val doneNow = completedFiles.incrementAndGet()
                                val bytesNow = downloadedBytes.get()
                                maybeEmitProgress(
                                    lastUiEmitMs = lastUiEmitMs,
                                    force = doneNow == uniqueEntries.size,
                                    state = DownloadProgress(
                                        isDownloading = true,
                                        currentFileName = entry.label,
                                        completedFiles = doneNow,
                                        totalFiles = uniqueEntries.size,
                                        downloadedBytes = bytesNow,
                                        totalBytes = totalBytes.coerceAtLeast(bytesNow),
                                        speedBytesPerSec = computeSpeed(bytesNow, startTimeMs),
                                        statusMessage = phaseLabel
                                    ),
                                    callback = onProgress
                                )
                            }
                        }
                    }
                }
            }

            val finalBytes = downloadedBytes.get()
            emitProgress(
                DownloadProgress(
                    isDownloading = false,
                    currentFileName = "",
                    completedFiles = uniqueEntries.size,
                    totalFiles = uniqueEntries.size,
                    downloadedBytes = finalBytes,
                    totalBytes = totalBytes.coerceAtLeast(finalBytes),
                    speedBytesPerSec = computeSpeed(finalBytes, startTimeMs),
                    statusMessage = "$phaseLabel complete"
                ),
                onProgress
            )
        }.onFailure { err ->
            emitProgress(
                DownloadProgress(
                    isDownloading = false,
                    statusMessage = "Download failed: ${err.message ?: "Unexpected I/O error"}"
                ),
                onProgress
            )
        }
    }

    private fun verifyExistingFile(entry: DownloadEntry): Boolean {
        if (!entry.destination.exists() || !entry.destination.isFile || entry.destination.length() == 0L) {
            return false
        }
        if (entry.expectedSize > 0L && entry.destination.length() != entry.expectedSize) {
            return false
        }
        return verifySha1(entry.destination, entry.expectedSha1)
    }

    private fun preparePartOffset(entry: DownloadEntry): Long {
        val partFile = partFileFor(entry.destination)
        if (!partFile.exists()) return 0L
        val len = partFile.length()
        if (entry.expectedSize > 0L && len > entry.expectedSize) {
            partFile.delete()
            return 0L
        }
        return len
    }

    private fun downloadWithResumeAndSha1(
        entry: DownloadEntry,
        onBytesDelta: (Long) -> Unit
    ) {
        if (entry.url.isBlank()) {
            throw IOException("Empty download URL for ${entry.label}")
        }
        entry.destination.absoluteFile.parentFile?.mkdirs()
        val partFile = partFileFor(entry.destination)

        var attempt = 0
        while (attempt < 2) {
            attempt++
            val existingOffset = if (partFile.exists()) partFile.length() else 0L
            val reqBuilder = Request.Builder().url(entry.url)
            if (existingOffset > 0L) {
                reqBuilder.header("Range", "bytes=$existingOffset-")
            }

            var retryFromScratch = false
            httpClient.newCall(reqBuilder.build()).execute().use { response ->
                if (response.code == 416 && existingOffset > 0L) {
                    partFile.delete()
                    retryFromScratch = true
                    return@use
                }

                val isPartial = response.code == 206 && existingOffset > 0L
                if (!response.isSuccessful && !isPartial) {
                    throw IOException("HTTP ${response.code} downloading ${entry.label} (${entry.url})")
                }

                val append = isPartial
                if (!append && existingOffset > 0L) {
                    partFile.delete()
                }

                val body = response.body ?: throw IOException("Empty response body for ${entry.label}")
                val buffer = ByteArray(STREAM_BUFFER_BYTES)

                body.byteStream().use { input ->
                    FileOutputStream(partFile, append).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            onBytesDelta(read.toLong())
                        }
                    }
                }
            }
            if (!retryFromScratch) break
        }

        if (!entry.expectedSha1.isNullOrBlank() && !verifySha1(partFile, entry.expectedSha1)) {
            partFile.delete()
            throw IOException("SHA-1 verification failed for ${entry.label} (expected ${entry.expectedSha1})")
        }

        if (entry.destination.exists()) {
            entry.destination.delete()
        }
        if (!partFile.renameTo(entry.destination)) {
            partFile.copyTo(entry.destination, overwrite = true)
            partFile.delete()
        }
    }

    fun verifySha1(file: File, expectedSha1: String?): Boolean {
        if (!file.exists() || !file.isFile || file.length() == 0L) return false
        if (expectedSha1.isNullOrBlank()) return true

        return runCatching {
            val digest = MessageDigest.getInstance("SHA-1")
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            FileInputStream(file).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    digest.update(buffer, 0, read)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            actual.equals(expectedSha1, ignoreCase = true)
        }.getOrDefault(false)
    }

    private fun partFileFor(destination: File): File =
        File(destination.absoluteFile.parentFile, "${destination.name}.part")

    private fun computeSpeed(bytesNow: Long, startTimeMs: Long): Long {
        val elapsedSec = ((System.currentTimeMillis() - startTimeMs) / 1000.0).coerceAtLeast(0.25)
        return (bytesNow / elapsedSec).toLong()
    }

    private fun maybeEmitProgress(
        lastUiEmitMs: AtomicLong,
        force: Boolean,
        state: DownloadProgress,
        callback: ((DownloadProgress) -> Unit)?
    ) {
        val now = System.currentTimeMillis()
        val prev = lastUiEmitMs.get()
        if (force || now - prev >= PROGRESS_THROTTLE_MS) {
            if (lastUiEmitMs.compareAndSet(prev, now) || force) {
                emitProgress(state, callback)
            }
        }
    }

    fun publishStatus(
        state: DownloadProgress,
        callback: ((DownloadProgress) -> Unit)? = null
    ) {
        emitProgress(state, callback)
    }

    private fun emitProgress(
        state: DownloadProgress,
        callback: ((DownloadProgress) -> Unit)?
    ) {
        _progress.value = state
        callback?.invoke(state)
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENCY = 4
        private const val STREAM_BUFFER_BYTES = 16 * 1024
        private const val PROGRESS_THROTTLE_MS = 80L
    }
}
