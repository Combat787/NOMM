package com.combat.nomm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import net.sf.sevenzipjbinding.*
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.URLDecoder

/** Derives a safe local file name from a download URL when the download is not an archive. */
internal fun fallbackFileName(url: String, modId: String): String {
    val raw = url.substringBefore('#').substringBefore('?').substringAfterLast('/')
    val decoded = runCatching { URLDecoder.decode(raw, Charsets.UTF_8) }.getOrDefault(raw).trim()
    return decoded.takeIf { it.isNotEmpty() && !it.contains('/') && !it.contains('\\') } ?: "$modId.bin"
}

/**
 * Unpacks [source] into the empty directory [target]. A [source] that is not an archive is copied there as
 * [fallbackName], which is how mods that ship as a single DLL get installed.
 */
internal suspend fun extractArchive(source: File, fallbackName: String, target: File) = withContext(Dispatchers.IO) {
    val safeFallback = fallbackName.trim().ifEmpty { source.name.ifEmpty { "download.bin" } }
    val isArchive = RandomAccessFile(source, "r").use { file ->
        val archive = try {
            SevenZip.openInArchive(null, RandomAccessFileInStream(file))
        } catch (_: SevenZipException) {
            null
        }
        archive?.use { extractEntries(it, safeFallback, target, coroutineContext.job) }
        archive != null
    }
    if (!isArchive) source.copyTo(resolveArchiveEntry(target, safeFallback))
    if (target.walk().none { it.isFile && it.length() > 0 }) throw IOException("The download is empty.")
}

private fun extractEntries(archive: IInArchive, fallbackName: String, target: File, job: Job) {
    val indices = IntArray(archive.numberOfItems) { it }
    val directories = mutableListOf<File>()
    // Resolved up front, so an unsafe path is rejected before anything is written. Directories become null.
    val files = indices.map { index ->
        // Single-file formats such as gzip may not store a name.
        val path = archive.getStringProperty(index, PropID.PATH).orEmpty()
            .ifEmpty { fallbackName.substringBeforeLast('.').ifEmpty { fallbackName } }
        val file = resolveArchiveEntry(target, path)
        if (archive.getProperty(index, PropID.IS_FOLDER) == true) {
            directories.add(file)
            null
        } else {
            file
        }
    }
    directories.forEach { it.mkdirs() }

    // One pass over all entries. Extracting them one by one would decompress a solid 7z from the start every time.
    val callback = ExtractCallback(files, job)
    try {
        archive.extract(indices, false, callback)
    } catch (e: SevenZipException) {
        throw callback.failure ?: e
    } finally {
        callback.closeCurrent()
    }
    callback.failure?.let { throw it }
}

private class ExtractCallback(private val files: List<File?>, private val job: Job) : IArchiveExtractCallback {
    /** The original exception, which the native library would otherwise hide behind a SevenZipException. */
    var failure: Throwable? = null
        private set

    private var current: File? = null
    private var output: OutputStream? = null

    override fun getStream(index: Int, mode: ExtractAskMode): ISequentialOutStream? = guarded {
        closeCurrent()
        val file = files[index]
        if (mode != ExtractAskMode.EXTRACT || file == null) return@guarded null

        file.parentFile?.mkdirs()
        val stream = file.outputStream()
        current = file
        output = stream
        ISequentialOutStream { data ->
            guarded {
                job.ensureActive()
                stream.write(data)
                data.size
            }
        }
    }

    override fun setOperationResult(result: ExtractOperationResult) = guarded {
        closeCurrent()
        if (result != ExtractOperationResult.OK) {
            throw IOException("The archive is damaged or unsupported: ${current?.name ?: "unknown entry"} ($result).")
        }
    }

    override fun prepareOperation(mode: ExtractAskMode) = Unit
    override fun setTotal(total: Long) = Unit
    override fun setCompleted(complete: Long) = Unit

    fun closeCurrent() {
        output?.close()
        output = null
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        if (failure == null) failure = e
        throw SevenZipException(e.message, e)
    }
}
