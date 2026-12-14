package com.combat.nomm

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import io.github.vinceglb.filekit.*
import io.github.vinceglb.filekit.dialogs.*
import io.github.vinceglb.filekit.utils.toKotlinxIoPath
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.io.path.isSameFileAs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

object LocalMods {
    val isBepInExInstalled: StateFlow<Boolean>
        field = MutableStateFlow(false)

    val isGameExeFound: StateFlow<Boolean>
        field = MutableStateFlow(false)

    val mods: Map<String, ModMeta>
        field = mutableStateMapOf<String, ModMeta>()

    val protectedIds = setOf("NOMM-Integration", "NOSMR")

    var nosmrExportJob: Job? = null

    val refreshInProgress = Mutex(false)

    /** Held while installed mods are scanned, moved or replaced. Otherwise a toggle could move files mid-update. */
    val filesLock = Any()


    fun exportMods() {
        scope.launch {
            val currentInstant = Clock.System.now()
            val dt = currentInstant.toLocalDateTime(TimeZone.currentSystemDefault())

            val year = dt.year
            val month = dt.month.number.toString().padStart(2, '0')
            val day = dt.day.toString().padStart(2, '0')
            val hour = dt.hour.toString().padStart(2, '0')
            val minute = dt.minute.toString().padStart(2, '0')
            val second = dt.second.toString().padStart(2, '0')

            val file = FileKit.openFileSaver(
                suggestedName = "${year}-${month}-${day}_${hour}-${minute}-${second}",
                defaultExtension = "nommpack",
                directory = null,
                dialogSettings = FileKitDialogSettings.createDefault()
            )
            exportMods(file)
        }
    }

    fun addFilesToPlugins(files: List<File>) {
        val targetError = validateNuclearOptionModTarget()
        if (targetError != null) {
            reportNommError("Cannot add mod files", targetError)
            return
        }

        val bepinexFolder = SettingsManager.bepInExFolder ?: return
        val pluginsDir = File(bepinexFolder, "plugins")
        if (!pluginsDir.exists() && !pluginsDir.mkdirs()) {
            reportNommError("Cannot add mod files", "Could not create ${pluginsDir.absolutePath}.")
            return
        }
        val pluginsError = validateWritableDirectory(pluginsDir)
        if (pluginsError != null) {
            reportNommError("Cannot add mod files", pluginsError)
            return
        }
        files.forEach { file ->
            val destinationFile = File(pluginsDir, file.name)
            file.moveTo(destinationFile)
        }
        refresh()
    }

    fun addFromFile() {
        scope.launch {
            val files = FileKit.openFilePicker(
                mode = FileKitMode.Multiple(),
                dialogSettings = FileKitDialogSettings("Add From Files"),
            )

            if (!files.isNullOrEmpty()) {
                addFilesToPlugins(files.map { it.file })
            }
        }
    }

    fun importMods() {
        scope.launch {
            val file = FileKit.openFilePicker(
                dialogSettings = FileKitDialogSettings("Import Modpack"),
                type = FileKitType.File("nomm.json", "nommpack"),
            )

            importMods(file)
        }
    }

    fun importMods(file: PlatformFile?) {
        scope.launch {
            file?.let { platformFile ->
                val targetError = validateNuclearOptionModTarget()
                if (targetError != null) {
                    reportNommError("Cannot import modpack", targetError)
                    return@let
                }

                val bepinexFolder = SettingsManager.bepInExFolder ?: return@let
                val pluginsDir = File(bepinexFolder, "plugins")
                if (!pluginsDir.exists() && !pluginsDir.mkdirs()) {
                    reportNommError("Cannot import modpack", "Could not create ${pluginsDir.absolutePath}.")
                    return@let
                }
                val pluginsError = validateWritableDirectory(pluginsDir)
                if (pluginsError != null) {
                    reportNommError("Cannot import modpack", pluginsError)
                    return@let
                }

                val jsonString: String? = try {
                    if (platformFile.extension == "json") {
                        platformFile.readString()
                    } else {
                        importZipMods(platformFile.file, pluginsDir)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reportNommError("Modpack import failed", e.message ?: "See the terminal for details.")
                    return@let
                }

                val imported = jsonString?.let { json.decodeFromString<List<PackageReference>>(it) }

                RepoMods.fetchManifest()
                imported?.forEach {
                    mods[it.id] ?: run {
                        RepoMods.installMod(it.id, it.version)
                    }
                }

                val importedIds = imported?.map { it.id }
                mods.forEach { (_, meta) ->
                    if (meta.id in protectedIds) return@forEach
                    if (importedIds?.contains(meta.id) == true) {
                        meta.enable()
                    } else {
                        meta.disable()
                    }
                }
            }
        }
    }

    private suspend fun importZipMods(file: File, pluginsDir: File): String? {
        val stagingDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("nomm-modpack-")
        }.toFile()
        try {
            var modlist: String? = null
            val warnedMods = mutableSetOf<String>()

            ZipInputStream(file.inputStream()).use { zipStream ->
                var entry = zipStream.nextEntry

                while (entry != null) {
                    when {
                        entry.name.endsWith("modlist.nomm.json") -> {
                            if (!entry.isDirectory) {
                                modlist = zipStream.readBytes().decodeToString()
                            }
                        }

                        entry.name.startsWith("mods/") -> {
                            val fileName = entry.name.removePrefix("mods/")
                            if (fileName.isNotEmpty()) {
                                val stagedFile = resolveArchiveEntry(stagingDir, fileName)
                                val rootModName = fileName.substringBefore('/')
                                if (warnedMods.add(rootModName)) {
                                    suspendCancellableCoroutine { continuation ->
                                        SettingsManager.criticalInformation.add(
                                            Triple(
                                                buildAnnotatedString {
                                                    append("Modpack includes the Local Mod ")

                                                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                                        append(
                                                            rootModName
                                                        )
                                                    }
                                                },
                                                buildAnnotatedString { append("Make sure you trust the source, or remove the mod to stay safe.") },
                                                continuation
                                            )
                                        )
                                    }
                                }

                                if (entry.isDirectory) {
                                    if (!stagedFile.exists() && !stagedFile.mkdirs()) {
                                        error("Could not create staging directory for $fileName")
                                    }
                                } else {
                                    stagedFile.parentFile?.mkdirs()
                                    stagedFile.outputStream().use { outStream ->
                                        zipStream.copyTo(outStream)
                                    }
                                }
                            }
                        }
                    }
                    entry = zipStream.nextEntry
                }
            }

            applyStagedModpackFiles(stagingDir, pluginsDir)
            refresh()
            return modlist ?: run {
                suspendCancellableCoroutine { continuation ->
                    SettingsManager.criticalInformation.add(
                        Triple(
                            buildAnnotatedString { append("Modpack does not include a Modlist.") },
                            buildAnnotatedString { append("Local Mods from the Modpack have been added.") },
                            continuation
                        )
                    )
                }
                null
            }
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    private fun applyStagedModpackFiles(stagingDir: File, pluginsDir: File) {
        stagingDir.walkTopDown().forEach { source ->
            if (source == stagingDir) return@forEach
            if (Files.isSymbolicLink(source.toPath())) {
                throw SecurityException("Modpack contains a symbolic link: ${source.name}")
            }

            val relativePath = stagingDir.toPath().relativize(source.toPath()).toString()
            val destination = resolveArchiveEntry(pluginsDir, relativePath)
            if (Files.isSymbolicLink(destination.toPath())) {
                throw SecurityException("Cannot replace symbolic link: ${destination.absolutePath}")
            }

            if (source.isDirectory) {
                if (!destination.exists() && !destination.mkdirs()) {
                    error("Could not create ${destination.absolutePath}")
                }
            } else {
                destination.parentFile?.mkdirs()
                source.copyTo(destination, overwrite = true)
            }
        }
    }


    fun loadInstalledModMeta(file: File, isEnabled: Boolean) {
        val bepinexFolder = SettingsManager.bepInExFolder
        if (bepinexFolder == null || !isBepInExInstallationComplete(SettingsManager.gameFolder)) {
            isBepInExInstalled.value = false
            mods.clear()
            return
        }
        isBepInExInstalled.value = true

        isGameExeFound.value = SettingsManager.gameFolder?.let { File(it, "NuclearOption.exe").exists() } ?: false


        val metaFile = if (file.isDirectory) File(file, "meta.json") else null
        val meta = if (metaFile?.exists() == true) {
            runCatching { json.decodeFromString<ModMeta>(metaFile.readText()) }.getOrNull()
        } else null

        val id = meta?.id ?: file.name
        val existing = mods[id]

        if (existing != null) {
            val currentVersion = meta?.artifact?.version
            val existingVersion = existing.artifact?.version

            if (existing.file?.toPath()?.isSameFileAs(file.toPath()) ?: false) {


                val isNewer = if (currentVersion != null && existingVersion != null) {
                    currentVersion > existingVersion
                } else {
                    file.lastModified() > existing.file.lastModified()
                }

                if (isNewer) {
                    existing.file.deleteRecursively()
                } else {
                    file.deleteRecursively()
                }
            }
        }

        mods[id] = (meta ?: ModMeta(id = id)).copy(
            file = file,
            enabled = isEnabled,
            isUnidentified = meta == null
        )


        if (file.isDirectory) {
            val addonFolder = File(file, "addons")

        }
    }

    fun loadInstalledModMetas() = synchronized(filesLock) { scanInstalledMods() }

    private fun scanInstalledMods() {
        val bepinexFolder = SettingsManager.bepInExFolder
        if (bepinexFolder == null || !isBepInExInstallationComplete(SettingsManager.gameFolder)) {
            isBepInExInstalled.value = false
            mods.clear()
            return
        }
        isBepInExInstalled.value = true

        isGameExeFound.value = SettingsManager.gameFolder?.let { File(it, "NuclearOption.exe").exists() } ?: false

        val plugins = File(bepinexFolder, "plugins").apply { mkdirs() }
        val disabled = File(bepinexFolder, "disabledPlugins").apply { mkdirs() }
        val foundMods = mutableMapOf<String, ModMeta>()

        fun scan(root: File, isEnabled: Boolean, depth: Int = 0) {
            if (depth > 10) return
            val children = root.listFiles() ?: return

            for (file in children) {
                if (file.name == "addons" || file.name == "meta.json") continue

                val metaJson = if (file.isDirectory) File(file, "meta.json") else null
                val meta = if (metaJson?.exists() == true) {
                    runCatching { json.decodeFromString<ModMeta>(metaJson.readText()) }.getOrNull()
                } else null

                val id = meta?.id ?: file.name
                val existing = foundMods[id]

                if (existing != null) {
                    val currentVersion = meta?.artifact?.version
                    val existingVersion = existing.artifact?.version

                    val isNewer = if (currentVersion != null && existingVersion != null) {
                        currentVersion > existingVersion
                    } else {
                        file.lastModified() > (existing.file?.lastModified() ?: 0L)
                    }

                    if (isNewer) {
                        existing.file?.deleteRecursively()
                    } else {
                        file.deleteRecursively()
                        continue
                    }
                }

                foundMods[id] = (meta ?: ModMeta(id = id)).copy(
                    file = file,
                    enabled = isEnabled,
                    isUnidentified = meta == null
                )

                if (file.isDirectory) {
                    val addonFolder = File(file, "addons")
                    if (addonFolder.exists()) scan(addonFolder, isEnabled, depth + 1)
                }
            }
        }

        scan(plugins, true)
        scan(disabled, false)

        recalculateAllProblems(foundMods)
    }

    fun recalculateAllProblems(sourceMods: Map<String, ModMeta> = mods) {
        val modsWithProblems = sourceMods.mapValues { (_, meta) ->
            val repoMod = RepoMods.mods.value[meta.id]
            val artifact = repoMod?.artifacts?.maxByOrNull { it.version }
            val hasUpdate =
                artifact != null && meta.artifact?.version?.let { it < artifact.version } ?: true

            val probs = meta.retrieveProblems(sourceMods)
            meta.copy(
                hasUpdate = hasUpdate,
                problems = probs,
            )
        }
        // Atomic, so that other threads never see an empty library.
        Snapshot.withMutableSnapshot {
            mods.clear()
            mods.putAll(modsWithProblems)
        }
    }


    fun updateModState(id: String, meta: ModMeta?) {
        if (meta == null) mods.remove(id) else mods[id] = meta
        recalculateAllProblems()
    }

    fun refresh() {
        refreshInProgress.withLockOrSkip {
            loadInstalledModMetas()
            RepoMods.fetchManifest()

            val ver = Version(1, 2, 5)
            val id = "NOSMR"
            val downloadUrl = "https://github.com/RaylaValdez/NOSMR/releases/download/v1.2.5/NOSMR.dll"
            val hash = "sha256:8248fc1bf5d02ddbc38d2c8aafddca68a2669bdc2dc10c706d1206585319dccd"


            val installedMod = mods[id]
            if (installedMod != null) {
                val currentVersion = installedMod.artifact?.version
                if (currentVersion == ver) return
            }


            RepoMods.installMod(
                ModMeta(id = id, artifact = Artifact(version = ver, downloadUrl = downloadUrl)),
                downloadUrl,
                hash,
            ) { SettingsManager.config.value.nosmr }
        }
    }

    fun enableAll() {
        mods.forEach { (_, meta) ->
            meta.enable()
        }
    }

    fun disableAll() {
        mods.forEach { (_, meta) ->
            if (meta.id in protectedIds) return@forEach
            meta.disable()
        }
    }

		fun uninstallAll() {
        mods.forEach { (_, meta) ->
            if (meta.id in protectedIds) return@forEach
            meta.uninstall()
        }
    }

    fun updateAll() {
        mods.forEach { (_, meta) ->
            if (meta.hasUpdate) meta.update()
        }
    }
}

suspend fun exportMods(file: PlatformFile?) {
    val byteStream = ByteArrayOutputStream()
    ZipOutputStream(byteStream).use { zipStream ->
        val modList = json.encodeToString(
            LocalMods.mods.filter { it.value.enabled == true }
                .map { PackageReference(it.value.id, it.value.artifact?.version) }
        )
        zipStream.putNextEntry(ZipEntry("modlist.nomm.json"))
        zipStream.write(modList.toByteArray())
        zipStream.closeEntry()

        LocalMods.mods
            .asSequence()
            .filter { it.value.enabled == true }
            .filter { it.value.isUnidentified }.mapNotNull { it.value.file }
            .filter { it.exists() }
            .toList()
            .forEach { modFile ->
                if (modFile.isDirectory) {
                    modFile.walkTopDown().forEach { file ->
                        val relativePath = file.relativeTo(modFile.parentFile).path.replace('\\', '/')
                        if (file.isDirectory) {
                            zipStream.putNextEntry(ZipEntry("mods/$relativePath/"))
                        } else {
                            zipStream.putNextEntry(ZipEntry("mods/$relativePath"))
                            file.inputStream().use { fileStream -> fileStream.copyTo(zipStream) }
                        }
                        zipStream.closeEntry()
                    }
                } else {
                    zipStream.putNextEntry(ZipEntry("mods/${modFile.name}"))
                    modFile.inputStream().use { fileStream -> fileStream.copyTo(zipStream) }
                    zipStream.closeEntry()
                }
            }
    }
    file?.write(byteStream.toByteArray())
}

@Serializable
data class ModMeta(
    val id: String,
    val artifact: Artifact? = null,
    @Transient val enabled: Boolean? = null,
    @Transient val file: File? = null,
    @Transient val addons: List<ModMeta> = listOf(),
    @Transient val isUnidentified: Boolean = false,
    @Transient val hasUpdate: Boolean = false,
    @Transient val problems: List<String> = emptyList(),
) {
    fun retrieveProblems(installedMods: Map<String, ModMeta> = LocalMods.mods): List<String> {
        if (enabled != true) return emptyList()

        val foundProblems = mutableListOf<String>()

        artifact?.dependencies?.forEach { dep ->
            val depMod = installedMods[dep.id]
            if (depMod == null) {
                foundProblems.add("Dependency ${dep.id} not found")
            } else if (depMod.enabled == false) {
                foundProblems.add("Dependency ${dep.id} is disabled")
            }
        }

        artifact?.extends?.id?.let { parentId ->
            val parentMod = installedMods[parentId]
            if (parentMod == null) {
                foundProblems.add("Extended $parentId not found")
            } else if (parentMod.enabled == false) {
                foundProblems.add("Extended $parentId is disabled")
            }
        }

        return foundProblems
    }

    fun resolveProblems() {
        if (enabled != true) return

        artifact?.dependencies?.forEach { dep ->
            val depMod = LocalMods.mods[dep.id]
            if (depMod == null) {
                RepoMods.installMod(dep.id, null)
            } else if (depMod.enabled == false) {
                depMod.enable()
            }
        }

        artifact?.extends?.id?.let { parentId ->
            val parentMod = LocalMods.mods[parentId]
            if (parentMod == null) {
                RepoMods.installMod(parentId, null)
            } else if (parentMod.enabled == false) {
                parentMod.enable()
            }
        }
        LocalMods.refresh()
    }

    fun giveNOSMRnommpack() {
        LocalMods.nosmrExportJob?.cancel()
        LocalMods.nosmrExportJob = scope.launch {
            delay(500.milliseconds)
            val file = LocalMods.mods["NOSMR"]?.file?.toKotlinxIoPath()?.let {
                PlatformFile(it)
            } ?: return@launch
            val modpacks = file / "modpacks"
            modpacks.createDirectories()
            exportMods(modpacks / "current.nommpack")
        }
    }

    fun enable(visited: MutableSet<String> = mutableSetOf()): Boolean =
        synchronized(LocalMods.filesLock) { moveToEnabled(visited) }

    private fun moveToEnabled(visited: MutableSet<String>): Boolean {
        if (!visited.add(id)) return true
        val currentSelf = LocalMods.mods[id] ?: this
        val currentFile = currentSelf.file ?: return false
        if (currentSelf.enabled == true && currentFile.exists()) return true

        artifact?.extends?.id?.let { parentId ->
            val parentMod = LocalMods.mods[parentId] ?: return false
            if (parentMod.enabled != true) {
                val success = parentMod.enable(visited)
                if (!success) return false
            }
        }

        val parentId = artifact?.extends?.id
        val targetDir = if (parentId != null) {
            val parentMod = LocalMods.mods[parentId] ?: return false
            val parentFile = parentMod.file ?: return false
            resolveArchiveEntry(parentFile, "addons/$id")
        } else {
            val bepinexFolder = SettingsManager.bepInExFolder ?: return false
            File(bepinexFolder, "plugins/${currentFile.name}")
        }

        if (currentFile.moveTo(targetDir)) {
            LocalMods.updateModState(id, currentSelf.copy(file = targetDir, enabled = true))
            giveNOSMRnommpack()
            return true
        }
        return false
    }

    fun disable(visited: MutableSet<String> = mutableSetOf()) =
        synchronized(LocalMods.filesLock) { moveToDisabled(visited) }

    private fun moveToDisabled(visited: MutableSet<String>) {
        if (!visited.add(id)) return
        val currentSelf = LocalMods.mods[id] ?: this
        val currentFile = currentSelf.file ?: return
        if (currentSelf.enabled == false || !currentFile.exists()) return

        LocalMods.mods.values.forEach { other ->
            if (other.artifact?.extends?.id == id && other.enabled == true) {
                other.disable(visited)
            }
        }

        val bepinexFolder = SettingsManager.bepInExFolder ?: return
        val destination = File(bepinexFolder, "disabledPlugins/${currentFile.name}")
        if (currentFile.moveTo(destination)) {
            LocalMods.updateModState(id, currentSelf.copy(file = destination, enabled = false))
            giveNOSMRnommpack()
        }
    }

    fun uninstall() {
        // A running update would bring the mod back.
        Installer.installStatuses.value[id]?.cancel()
        synchronized(LocalMods.filesLock) {
            disable()
            (LocalMods.mods[id]?.file ?: file)?.deleteRecursively()
            LocalMods.updateModState(id, null)
        }
    }

    fun update() {
        RepoMods.installMod(id, null)
    }
}

fun File.moveTo(destination: File): Boolean {
    if (!this.exists()) return false
    if (this.canonicalPath == destination.canonicalPath) return true

    return runCatching {
        if (destination.exists() && !destination.deleteRecursively()) return false
        destination.parentFile?.mkdirs()
        Files.move(
            toPath(),
            destination.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )
        true
    }.getOrElse {
        moveAcrossFilesystems(destination)
    }
}

private fun File.moveAcrossFilesystems(destination: File): Boolean {
    // Isolate on the source filesystem first: if any file inside is locked (e.g. game running),
    // the atomic rename fails immediately without leaving the original half-deleted.
    val parent = this.absoluteFile.parentFile ?: return false
    val isolated = File(parent, ".nomm-move-${UUID.randomUUID()}")
    val isolatedOk = runCatching {
        Files.move(toPath(), isolated.toPath(), StandardCopyOption.ATOMIC_MOVE)
        true
    }.getOrDefault(false)
    if (!isolatedOk) return false

    return try {
        if (destination.exists() && !destination.deleteRecursively()) {
            runCatching { Files.move(isolated.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE) }
            return false
        }
        destination.parentFile?.mkdirs()
        isolated.copyRecursively(destination, overwrite = true)
        isolated.deleteRecursively()
        true
    } catch (_: Throwable) {
        destination.deleteRecursively()
        runCatching { Files.move(isolated.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE) }
        false
    }
}

inline fun <T> Mutex.withLockOrSkip(skipped: () -> Unit = {}, action: () -> T): T? {
    return if (tryLock()) {
        try {
            action()
        } finally {
            unlock()
        }
    } else {
        skipped()
        null
    }
}