package com.combat.nomm

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import okio.ByteString.Companion.toByteString
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.days

object Installer {
    private val PARTIAL_DOWNLOAD_LIFETIME = 7.days

    val locks = ConcurrentHashMap<String, Mutex>()
    val bepinexStatus = MutableStateFlow<TaskState?>(null)
    val installStatuses = MutableStateFlow<Map<String, TaskState>>(emptyMap())

    fun installMod(
        modId: String, url: String, dir: File,
        hash: String?,
        gameFolder: File,
        isBepInEx: Boolean = false,
        onError: (Throwable) -> Unit = {},
        onSuccess: () -> Unit,
    ) {
        scope.launch {
            // Never removed: two downloads of the same mod would write to the same partial file.
            locks.getOrPut(modId) { Mutex() }.withLockOrSkip {
                val workDir = workDirOf(gameFolder)
                val download = File(workDir, partialDownloadName(modId, url))
                var stagingDir: File? = null
                val discardPartial = AtomicBoolean(false)
                val currentJob = coroutineContext[Job]
                val cancelAction: () -> Unit = {
                    discardPartial.set(true)
                    currentJob?.cancel()
                }

                updateState(modId, TaskState(TaskState.Phase.DOWNLOADING, onCancel = cancelAction), isBepInEx)

                try {
                    val sha256 = if (SettingsManager.config.value.ignoreHashMismatch) null else parseSha256(hash)
                    withContext(Dispatchers.IO) { Files.createDirectories(workDir.toPath()) }
                    downloadToFile(NetworkClient.client, url, download, sha256) { progress ->
                        updateState(modId, TaskState(TaskState.Phase.DOWNLOADING, progress, cancelAction), isBepInEx)
                    }

                    // The download is complete. If unpacking fails, the file is bad and must not be resumed.
                    discardPartial.set(true)
                    updateState(modId, TaskState(TaskState.Phase.EXTRACTING, onCancel = cancelAction), isBepInEx)

                    withContext(Dispatchers.IO) {
                        val staging = Files.createTempDirectory(workDir.toPath(), "staging-").toFile()
                        stagingDir = staging
                        extractArchive(download, fallbackFileName(url, modId), staging)
                        if (isBepInEx) {
                            validateBepInExStaging(staging)
                            mergeStagedFiles(staging, dir)
                        } else {
                            promoteStagedDirectory(staging, dir)
                        }
                    }

                    onSuccess()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // Includes errors such as a missing native library, so that no install ever stops silently.
                    Log.log("Install failed for $modId: $e")
                    runCatching { onError(e) }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        stagingDir?.deleteRecursively()
                        if (discardPartial.get()) {
                            download.delete()
                            etagFileOf(download).delete()
                        }
                    }
                    clearStatus(modId, isBepInEx)
                }
            }
        }
    }

    /** Removes leftovers of a crashed session. Recent partial downloads are kept so they can be resumed. */
    fun cleanUpWorkDir(gameFolder: File) {
        val workDir = workDirOf(gameFolder)
        val oldest = System.currentTimeMillis() - PARTIAL_DOWNLOAD_LIFETIME.inWholeMilliseconds
        val entries = workDir.listFiles() ?: return
        entries.forEach { file ->
            when {
                file.isDirectory -> file.deleteRecursively()
                file.name.endsWith(".etag") -> {
                    val part = File(file.path.removeSuffix(".etag"))
                    if (!part.exists() || part.lastModified() < oldest) file.delete()
                }
                file.lastModified() < oldest -> {
                    file.delete()
                    etagFileOf(file).delete()
                }
            }
        }
        workDir.delete()
    }

    // Inside the game folder so that moving a mod into place is a rename, even when the game is not on the system
    // drive. It also keeps large downloads off Linux systems' in-memory /tmp.
    private fun workDirOf(gameFolder: File) = File(gameFolder, ".nomm")

    private fun partialDownloadName(modId: String, url: String): String =
        "${(modId + "|" + url).encodeToByteArray().toByteString().sha256().hex().take(32)}.part"

    private fun validateBepInExStaging(stagingDir: File) {
        if (!File(stagingDir, "BepInEx").isDirectory) {
            throw IllegalStateException("The BepInEx archive did not contain a BepInEx directory")
        }
    }

    private fun promoteStagedDirectory(stagingDir: File, targetDir: File) {
        if (targetDir.exists()) {
            throw IllegalStateException("Install target already exists: ${targetDir.absolutePath}")
        }
        targetDir.parentFile?.mkdirs()

        try {
            Files.move(stagingDir.toPath(), targetDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            try {
                stagingDir.copyRecursively(targetDir, overwrite = false)
                stagingDir.deleteRecursively()
            } catch (copyError: Exception) {
                throw copyError
            }
        }
    }

    private suspend fun mergeStagedFiles(stagingDir: File, targetDir: File) {
        if (!targetDir.isDirectory) {
            throw IllegalStateException("BepInEx target is not a directory: ${targetDir.absolutePath}")
        }

        val createdFiles = mutableListOf<Path>()
        val createdDirectories = mutableListOf<Path>()

        try {
            stagingDir.walkTopDown().forEach { source ->
                currentCoroutineContext().ensureActive()
                if (source == stagingDir) return@forEach
                if (Files.isSymbolicLink(source.toPath())) {
                    throw SecurityException("BepInEx archive contains a symbolic link: ${source.name}")
                }

                val relativePath = stagingDir.toPath().relativize(source.toPath()).toString()
                val destination = resolveArchiveEntry(targetDir, relativePath).toPath()

                if (source.isDirectory) {
                    if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                        if (Files.isSymbolicLink(destination) || !Files.isDirectory(
                                destination,
                                LinkOption.NOFOLLOW_LINKS
                            )
                        ) {
                            throw IllegalStateException("Cannot create BepInEx directory: $destination")
                        }
                    } else {
                        createDirectories(destination, createdDirectories)
                    }
                } else {
                    if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                        if (Files.isSymbolicLink(destination) || Files.isDirectory(
                                destination,
                                LinkOption.NOFOLLOW_LINKS
                            )
                        ) {
                            throw IllegalStateException("Cannot install BepInEx file: $destination")
                        }
                        return@forEach
                    }

                    destination.parent?.let { createDirectories(it, createdDirectories) }
                    Files.copy(source.toPath(), destination, LinkOption.NOFOLLOW_LINKS)
                    createdFiles.add(destination)
                }
            }
        } catch (e: Exception) {
            createdFiles.asReversed().forEach { Files.deleteIfExists(it) }
            createdDirectories
                .sortedByDescending { it.nameCount }
                .forEach { Files.deleteIfExists(it) }
            throw e
        }
    }

    private fun createDirectories(path: Path, createdDirectories: MutableList<Path>) {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                throw IllegalStateException("Cannot create directory: $path")
            }
            return
        }

        val missingDirectories = mutableListOf<Path>()
        var current = path
        while (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            missingDirectories.add(current)
            current = current.parent ?: break
        }

        Files.createDirectories(path)
        createdDirectories.addAll(missingDirectories)
    }

    private fun updateState(id: String, state: TaskState, isBep: Boolean) {
        if (isBep) bepinexStatus.value = state
        else installStatuses.update { it + (id to state) }
    }

    private fun clearStatus(id: String, isBep: Boolean) {
        if (isBep) bepinexStatus.value = null
        else installStatuses.update { it - id }
    }
}

data class TaskState(
    val phase: Phase,
    val download: DownloadProgress? = null,
    val onCancel: (() -> Unit)? = null,
) {
    enum class Phase { DOWNLOADING, EXTRACTING }

    /** Null when the duration of the current phase is unknown. */
    val progress: Float?
        get() = when (phase) {
            Phase.DOWNLOADING -> download?.run { total?.takeIf { it > 0 }?.let { downloaded.toFloat() / it } }
            Phase.EXTRACTING -> null
        }

    val description: String
        get() = when (phase) {
            Phase.DOWNLOADING -> download?.run {
                val size = formatBytes(downloaded) + (total?.let { " / ${formatBytes(it)}" } ?: "")
                "$size at ${formatBytes(bytesPerSecond)}/s"
            } ?: "Connecting"

            Phase.EXTRACTING -> "Installing"
        }

    fun cancel() {
        onCancel?.invoke()
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> "%.2f GB".format(Locale.ROOT, bytes / 1e9)
    bytes >= 1_000_000 -> "%.1f MB".format(Locale.ROOT, bytes / 1e6)
    else -> "${bytes / 1000} kB"
}
