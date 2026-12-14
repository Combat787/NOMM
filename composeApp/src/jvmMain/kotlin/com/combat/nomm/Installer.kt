package com.combat.nomm

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okio.ByteString.Companion.toByteString
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.days

object Installer {
    private const val MAX_PARALLEL_INSTALLS = 3
    private const val RENAME_ATTEMPTS = 5
    private val PARTIAL_DOWNLOAD_LIFETIME = 7.days

    private val jobs = ConcurrentHashMap<String, Deferred<Boolean>>()
    private val slots = Semaphore(MAX_PARALLEL_INSTALLS)

    val bepinexStatus = MutableStateFlow<TaskState?>(null)
    val installStatuses = MutableStateFlow<Map<String, TaskState>>(emptyMap())

    /**
     * Downloads and unpacks [url] into a staging directory, waits for [dependencies], then calls [commit] to move the
     * staged files into place. Nothing in the game folder changes before [commit], which holds
     * [LocalMods.filesLock] and cannot be cancelled.
     *
     * Returns the running install when [modId] is already being installed. The returned [Deferred] resolves to `true`
     * on success, `false` on error, or cancels if the install (or a dependency) is cancelled.
     */
    fun install(
        modId: String,
        url: String,
        hash: String?,
        gameFolder: File,
        dependencies: List<Deferred<Boolean>> = emptyList(),
        onError: (Throwable) -> Unit = {},
        onSuccess: () -> Unit = {},
        commit: (staging: File) -> Unit,
    ): Deferred<Boolean> {
        val discardPartial = AtomicBoolean(false)
        val job = scope.async(start = CoroutineStart.LAZY) {
            val workDir = workDirOf(gameFolder)
            val download = File(workDir, partialDownloadName(modId, url))
            var staging: File? = null

            try {
                slots.withPermit {
                    val sha256 = if (hash == null || SettingsManager.config.value.ignoreHashMismatch) null else parseSha256(hash)
                    Files.createDirectories(workDir.toPath())
                    downloadToFile(NetworkClient.client, url, download, sha256) { progress ->
                        updateState(modId) { it.copy(phase = TaskState.Phase.DOWNLOADING, download = progress) }
                    }

                    // The download is complete. If unpacking fails, the file is bad and must not be resumed.
                    discardPartial.set(true)
                    updateState(modId) { it.copy(phase = TaskState.Phase.EXTRACTING, download = null) }
                    val stagingDir = Files.createTempDirectory(workDir.toPath(), "staging-").toFile()
                    staging = stagingDir
                    extractArchive(download, fallbackFileName(url, modId), stagingDir)
                }

                if (dependencies.isNotEmpty()) {
                    if (dependencies.any { !it.isCompleted }) {
                        updateState(modId) { it.copy(phase = TaskState.Phase.WAITING, download = null) }
                    }
                    for (dep in dependencies) {
                        val succeeded = try {
                            dep.await()
                        } catch (e: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            throw CancellationException("Dependency was cancelled.", e)
                        }
                        if (!succeeded) {
                            throw IllegalStateException("A required dependency could not be installed.")
                        }
                    }
                }

                updateState(modId) { it.copy(phase = TaskState.Phase.EXTRACTING, download = null) }
                synchronized(LocalMods.filesLock) {
                    ensureActive()
                    commit(staging!!)
                }
                onSuccess()
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Includes errors such as a missing native library, so that no install ever stops silently.
                Log.log("Install failed for $modId: $e")
                runCatching { onError(e) }
                false
            } finally {
                staging?.deleteRecursively()
                if (discardPartial.get()) {
                    download.delete()
                    etagFileOf(download).delete()
                }
            }
        }

        jobs.putIfAbsent(modId, job)?.let { running ->
            job.cancel()
            return running
        }
        job.invokeOnCompletion {
            jobs.remove(modId, job)
            clearStatus(modId)
        }
        setStatus(modId, TaskState(onCancel = {
            discardPartial.set(true)
            job.cancel()
        }))
        job.start()
        return job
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

    internal fun installBepInEx(staging: File, gameFolder: File) {
        validateBepInExStaging(staging)
        mergeStagedFiles(staging, gameFolder)
    }

    /**
     * Puts [staging] at [target], replacing [installed] if there is one. The previous files are restored when this
     * fails. [addons] are files inside [installed] that belong to other mods and are carried over.
     */
    internal fun replaceMod(staging: File, target: File, installed: File?, addons: List<File> = emptyList()) {
        val backupDir = Files.createTempDirectory(staging.parentFile.toPath(), "backup-").toFile()
        val backups = mutableListOf<Pair<File, File>>()
        val movedAddons = mutableListOf<Pair<File, File>>()
        try {
            listOfNotNull(installed, target).distinct().filter { it.exists() }.forEachIndexed { i, original ->
                val backup = File(backupDir, i.toString())
                try {
                    rename(original, backup)
                } catch (e: IOException) {
                    throw IOException("Could not replace ${original.absolutePath}. Is Nuclear Option still running?", e)
                }
                backups += original to backup
            }

            // Migrate add-ons from the backup into staging before promoting staging into target so any failure
            // rolls back cleanly without stranding add-ons inside backupDir.
            if (installed != null) {
                addons.forEach { addon ->
                    val backupAddon = backups.firstNotNullOfOrNull { (original, backup) ->
                        if (addon.startsWith(original)) backup.resolve(addon.relativeTo(original)) else null
                    } ?: return@forEach
                    if (!backupAddon.exists()) return@forEach
                    val stagedAddon = staging.resolve(addon.relativeTo(installed))
                    stagedAddon.deleteRecursively()
                    rename(backupAddon, stagedAddon)
                    movedAddons += backupAddon to stagedAddon
                }
            }

            rename(staging, target)
        } catch (e: Throwable) {
            movedAddons.asReversed().forEach { (backupAddon, stagedAddon) ->
                runCatching { rename(stagedAddon, backupAddon) }.onFailure(e::addSuppressed)
            }
            backups.asReversed().forEach { (original, backup) ->
                runCatching { rename(backup, original) }.onFailure(e::addSuppressed)
            }
            backupDir.delete()
            throw e
        }
        backupDir.deleteRecursively()
    }

    private fun rename(from: File, to: File) {
        to.parentFile?.mkdirs()
        repeat(RENAME_ATTEMPTS - 1) {
            try {
                return renameOnce(from, to)
            } catch (_: IOException) {
                // Virus scanners briefly lock new files on Windows.
                Thread.sleep(200)
            }
        }
        renameOnce(from, to)
    }

    private fun renameOnce(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            // BepInEx may be linked to another drive.
            if (!from.moveTo(to)) throw IOException("Could not move ${from.absolutePath} to ${to.absolutePath}.")
        }
    }

    private fun validateBepInExStaging(stagingDir: File) {
        if (!File(stagingDir, "BepInEx").isDirectory) {
            throw IllegalStateException("The BepInEx archive did not contain a BepInEx directory")
        }
    }

    private fun mergeStagedFiles(stagingDir: File, targetDir: File) {
        if (!targetDir.isDirectory) {
            throw IllegalStateException("BepInEx target is not a directory: ${targetDir.absolutePath}")
        }

        val createdFiles = mutableListOf<Path>()
        val createdDirectories = mutableListOf<Path>()

        try {
            stagingDir.walkTopDown().forEach { source ->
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

    private fun setStatus(id: String, state: TaskState) {
        if (id == BEPINEX_ID) bepinexStatus.value = state
        else installStatuses.update { it + (id to state) }
    }

    private fun updateState(id: String, change: (TaskState) -> TaskState) {
        if (id == BEPINEX_ID) bepinexStatus.update { state -> state?.let(change) }
        else installStatuses.update { states -> states[id]?.let { states + (id to change(it)) } ?: states }
    }

    private fun clearStatus(id: String) {
        if (id == BEPINEX_ID) bepinexStatus.value = null
        else installStatuses.update { it - id }
    }
}

internal const val BEPINEX_ID = "BepInEx"

data class TaskState(
    val phase: Phase = Phase.QUEUED,
    val download: DownloadProgress? = null,
    val onCancel: (() -> Unit)? = null,
) {
    enum class Phase { QUEUED, DOWNLOADING, EXTRACTING, WAITING }

    /** Null when the duration of the current phase is unknown. */
    val progress: Float?
        get() = when (phase) {
            Phase.QUEUED -> 0f
            Phase.DOWNLOADING -> download?.run { total?.takeIf { it > 0 }?.let { downloaded.toFloat() / it } }
            Phase.EXTRACTING, Phase.WAITING -> null
        }

    val description: String
        get() = when (phase) {
            Phase.QUEUED -> "Queued"
            Phase.DOWNLOADING -> download?.run {
                val size = formatBytes(downloaded) + (total?.let { " / ${formatBytes(it)}" } ?: "")
                "$size at ${formatBytes(bytesPerSecond)}/s"
            } ?: "Connecting"

            Phase.EXTRACTING -> "Installing"
            Phase.WAITING -> "Waiting for dependencies"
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
