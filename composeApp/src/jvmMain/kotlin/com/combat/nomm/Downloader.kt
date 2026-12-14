package com.combat.nomm

import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val BUFFER_SIZE = 256 * 1024
private val PROGRESS_INTERVAL = 100.milliseconds
private val sha256Pattern = Regex("(?:sha256:)?([0-9a-fA-F]{64})")

data class DownloadProgress(
    val downloaded: Long,
    val total: Long?,
    val bytesPerSecond: Long,
)

/** A failure that another attempt cannot fix. */
private class PermanentDownloadException(message: String) : IOException(message)

private val retryableClientErrors = setOf(
    HttpStatusCode.RequestTimeout,
    HttpStatusCode.TooManyRequests,
    HttpStatusCode.RequestedRangeNotSatisfiable,
)

/** Returns null when the manifest has no hash, and throws when it has one that can never match. */
internal fun parseSha256(hash: String?): ByteArray? {
    if (hash.isNullOrBlank()) return null
    val hex = sha256Pattern.matchEntire(hash.trim())?.groupValues?.get(1)
        ?: throw IllegalArgumentException("The manifest has an invalid SHA-256 hash: $hash")
    return hex.hexToByteArray()
}

/**
 * Streams [url] into [file]. A partial [file] left by an earlier attempt is resumed as long as the server still
 * serves the same ETag. On failure the partial file stays on disk so a later call can resume it.
 *
 * [attempts] counts consecutive attempts without progress, so a large download survives many short disconnects.
 */
internal suspend fun downloadToFile(
    client: HttpClient,
    url: String,
    file: File,
    sha256: ByteArray?,
    attempts: Int = 3,
    retryDelay: Duration = 1.seconds,
    onProgress: (DownloadProgress) -> Unit = {},
) {
    val etagFile = etagFileOf(file)
    var lastEtag: String? = readEtag(etagFile)
    var furthest = if (lastEtag != null) file.length() else 0L
    var failures = 0
    var etagResets = 0

    while (true) {
        try {
            val resumed = transfer(client, url, file, etagFile, onProgress)

            if (sha256 != null && !sha256Of(file).contentEquals(sha256)) {
                etagFile.delete()
                file.delete()
                val message = "The downloaded file does not match the hash in the manifest."
                // A stale partial file can cause this once. A clean download would only mismatch again.
                if (resumed) {
                    lastEtag = null
                    furthest = 0L
                    failures = 0
                    throw IOException(message)
                }
                throw PermanentDownloadException(message)
            }
            etagFile.delete()
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A disconnect can surface as any IOException, but cancellation may be hidden behind one too.
            currentCoroutineContext().ensureActive()

            val currentEtag = readEtag(etagFile)
            if (currentEtag != null && currentEtag != lastEtag && etagResets < attempts) {
                lastEtag = currentEtag
                furthest = 0L
                etagResets++
            }

            val partial = if (currentEtag != null) file.length() else 0L
            if (partial > furthest) {
                furthest = partial
                failures = 0
            }
            failures++
            if (failures >= attempts || e is PermanentDownloadException) throw e

            Log.log("Download of $url interrupted at $partial bytes, retrying: ${e.message}")
            delay(retryDelay * failures)
        }
    }
}

internal fun etagFileOf(file: File) = File(file.path + ".etag")

private fun readEtag(etagFile: File): String? =
    if (etagFile.exists()) etagFile.readText().trim().ifEmpty { null } else null

/** Returns whether the transfer continued a partial file. */
private suspend fun transfer(
    client: HttpClient,
    url: String,
    file: File,
    etagFile: File,
    onProgress: (DownloadProgress) -> Unit,
): Boolean = withContext(Dispatchers.IO) {
    val etag = if (file.length() > 0) readEtag(etagFile) else null
    val offset = if (etag != null) file.length() else 0L

    client.prepareGet(url) {
        // The default limit covers the whole body. The socket timeout still catches stalled connections.
        timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS }
        // Transparent gzip would make byte offsets and the content length meaningless.
        header(HttpHeaders.AcceptEncoding, "identity")
        if (etag != null) {
            header(HttpHeaders.Range, "bytes=$offset-")
            header(HttpHeaders.IfRange, etag)
        }
    }.execute { response ->
        val resuming = response.status == HttpStatusCode.PartialContent &&
                response.headers[HttpHeaders.ContentRange]?.startsWith("bytes $offset-") == true

        if (!resuming) {
            if (response.status != HttpStatusCode.OK) {
                val message = "The server answered with ${response.status}."
                val permanent = response.status.value in 400..499 && response.status !in retryableClientErrors
                // Keep the partial file across transient errors (5xx, 408, 429) so the next attempt can resume it.
                if (permanent || response.status == HttpStatusCode.RequestedRangeNotSatisfiable) {
                    etagFile.delete()
                    file.delete()
                }
                throw if (permanent) PermanentDownloadException(message) else IOException(message)
            }
            // Whatever is on disk is useless now: the file changed, or the server cannot resume.
            etagFile.delete()
            file.delete()
        }

        val start = if (resuming) offset else 0L
        val total = response.contentLength()?.let { it + start }
        val parentDir = file.absoluteFile.parentFile
        parentDir?.mkdirs()
        val free = parentDir?.usableSpace ?: 0L
        if (total != null && total - start > free) {
            throw PermanentDownloadException(
                "Not enough disk space: ${formatBytes(total - start)} needed, ${formatBytes(free)} available."
            )
        }

        if (!resuming) {
            // Weak ETags do not guarantee identical bytes.
            response.headers[HttpHeaders.ETag]?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/") }
                ?.let(etagFile::writeText)
        }

        val started = TimeSource.Monotonic.markNow()
        var lastReport = started
        var received = 0L
        var lastReportedBytes = 0L
        var smoothedSpeed = -1.0

        fun report(now: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow()) {
            val deltaMillis = (now - lastReport).inWholeMilliseconds
            val deltaBytes = received - lastReportedBytes
            val speed = if (deltaMillis >= PROGRESS_INTERVAL.inWholeMilliseconds) {
                val instant = deltaBytes * 1000.0 / deltaMillis
                smoothedSpeed = if (smoothedSpeed < 0) instant else smoothedSpeed * 0.65 + instant * 0.35
                lastReport = now
                lastReportedBytes = received
                smoothedSpeed.toLong()
            } else if (smoothedSpeed >= 0) {
                smoothedSpeed.toLong()
            } else {
                val elapsed = (now - started).inWholeMilliseconds.coerceAtLeast(1)
                received * 1000 / elapsed
            }
            onProgress(DownloadProgress(start + received, total, speed.coerceAtLeast(0L)))
        }

        val channel = response.bodyAsChannel()
        val buffer = ByteArray(BUFFER_SIZE)
        FileOutputStream(file, resuming).use { out ->
            report(started)
            while (true) {
                val count = channel.readAvailable(buffer, 0, buffer.size)
                if (count < 0) break
                out.write(buffer, 0, count)
                received += count
                val now = TimeSource.Monotonic.markNow()
                if (now - lastReport >= PROGRESS_INTERVAL) {
                    report(now)
                }
            }
        }
        report()

        if (total != null && start + received != total) {
            throw IOException("The connection closed after ${start + received} of $total bytes.")
        }
        resuming
    }
}

private suspend fun sha256Of(file: File): ByteArray = withContext(Dispatchers.IO) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(BUFFER_SIZE)
    file.inputStream().use { input ->
        while (true) {
            ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    digest.digest()
}
