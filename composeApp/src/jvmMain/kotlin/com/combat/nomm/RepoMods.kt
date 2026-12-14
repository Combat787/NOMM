package com.combat.nomm

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.io.File

object RepoMods {
    private val mutex = Mutex()

    val mods: StateFlow<Map<String, Extension>>
        field = MutableStateFlow(emptyMap())

    val latestGameVersion: StateFlow<Version?>
        field = MutableStateFlow(null)

    val isLoading: StateFlow<Boolean>
        field = MutableStateFlow(false)

    val manifestError: StateFlow<String?>
        field = MutableStateFlow(null)

    init {
        fetchManifest()
    }

    fun fetchManifest() {
        scope.launch {
            mutex.withLockOrSkip({
                Log.log("Manifest fetch already in progress, skipping")
                return@launch
            }) {
                try {
                    isLoading.value = true
                    val useFakeManifest = SettingsManager.config.value.fakeManifest
                    val networkFetched = if (useFakeManifest) null else NetworkClient.fetchManifest()
                    val fetched = networkFetched ?: if (useFakeManifest) {
                        fetchFakeManifest()
                    } else {
                        SettingsManager.cachedManifest.value.manifest.also { fallback ->
                            if (fallback.isEmpty()) {
                                manifestError.value =
                                    "Failed to fetch mod manifest from ${SettingsManager.config.value.manifestUrl}"
                            } else {
                                Log.log("Manifest fetch failed, using cached manifest with ${fallback.size} mods")
                            }
                        }
                    }
                    if (networkFetched != null || useFakeManifest) {
                        manifestError.value = null
                    }
                    val distinctMods = fetched.distinctBy { it.id }.associateBy { it.id }
                    ModsSearch.filterTags = distinctMods.map { it.value }.commonTagFilters()
                    mods.value = distinctMods
                    latestGameVersion.value = fetched.latestGameVersion()
                    ServerBrowser.modHashLookup = buildModHashLookup(mods.value.map { it.value })
                } finally {
                    isLoading.value = false
                }
            }

            val updatable =
                LocalMods.mods.filter { it.value.hasUpdate && (Installer.installStatuses.value[it.value.id] == null) }
                .mapNotNull { mods.value[it.key] }
            if (updatable.isNotEmpty() && !SettingsManager.config.value.ignoreNewUpdates) {
                val hasExistingUpdateNotification = SettingsManager.criticalInformation.any {
                    it.first.contains("Available Mod Update")
                }
                if (!hasExistingUpdateNotification) {
                    SettingsManager.criticalInformation.add(
                        Triple(
                            buildAnnotatedString {
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                    append("${updatable.size}")
                                }
                                append(" Available Mod Update${if (updatable.size > 1) "s" else ""}")
                            },
                            buildAnnotatedString {
                                append(updatable.joinToString(separator = "\n") { it.displayName })
                            },
                            null
                        )
                    )
                }
            }
        }
    }

    val launchOptionDialog = MutableStateFlow(false)

    /** Returns the running install, or null when there is nothing to do or it cannot start. */
    fun downloadBepInEx(): Deferred<Boolean>? {
        val url = "https://github.com/BepInEx/BepInEx/releases/download/v5.4.23.4/BepInEx_win_x64_5.4.23.4.zip"
        if (isBepInExInstallationComplete(SettingsManager.gameFolder)) {
            return null
        }

        val gameFolder = SettingsManager.gameFolder
        val gameFolderError = validateNuclearOptionGameFolder(gameFolder)
        if (gameFolderError != null || gameFolder == null) {
            reportNommError("Cannot install BepInEx", gameFolderError ?: "The game folder is not configured.")
            return null
        }

        if (System.getProperty("os.name").lowercase().let {
                !(it.contains("win") || it.contains("mac"))
            }) {
            launchOptionDialog.update { true }
        }

        return Installer.install(
            modId = BEPINEX_ID,
            url = url,
            hash = null,
            gameFolder = gameFolder,
            onError = { error ->
                reportNommError("BepInEx installation failed", error.message ?: "See the terminal for details.")
            },
            onSuccess = {
                runCatching {
                    val configDir = File(gameFolder, "BepInEx/config")
                    configDir.mkdirs()
                    File(configDir, "BepInEx.cfg").writeText(
                        """
                        [Chainloader]
                        HideManagerGameObject = true
                        """.trimIndent()
                    )
                }.onFailure { error ->
                    reportNommError("BepInEx configuration failed", error.message ?: "Could not write BepInEx.cfg.")
                }
                LocalMods.refresh()
            }
        ) { staging -> Installer.installBepInEx(staging, gameFolder) }
    }

    /**
     * Installs a mod and whatever it depends on. Returns the running install, or null when there is nothing to do or
     * it cannot start.
     */
    fun installMod(id: String, version: Version?, processing: MutableSet<String> = mutableSetOf()): Deferred<Boolean>? {
        if (id in processing) return null
        processing.add(id)

        val extension = mods.value[id] ?: return null
        val targetArtifact = version?.let { v -> extension.artifacts.find { it.version == v } }
            ?: extension.artifacts.maxByOrNull { it.version }
            ?: return null

        val currentVersion = LocalMods.mods[id]?.artifact?.version
        if (currentVersion != null && currentVersion == targetArtifact.version) return null

        val dependencies = (targetArtifact.dependencies + listOfNotNull(targetArtifact.extends))
            .mapNotNull { installMod(it.id, null, processing) }

        val downloadUrl = targetArtifact.resolvedDownloadUrl
        if (downloadUrl == null) {
            reportNommError(
                "Cannot install ${extension.displayName}",
                "This version has no download link in the manifest."
            )
            return null
        }

        return installMod(
            ModMeta(id = id, artifact = targetArtifact),
            downloadUrl,
            targetArtifact.hash,
            dependencies,
        ) { installed ->
            shouldEnableAfterInstall(
                wasInstalled = installed != null,
                wasEnabled = installed?.enabled == true,
            )
        }
    }


    /** [shouldEnable] receives the version that is being replaced, as it is when the new one is ready. */
    fun installMod(
        meta: ModMeta,
        url: String,
        hash: String?,
        dependencies: List<Deferred<Boolean>> = emptyList(),
        shouldEnable: (installed: ModMeta?) -> Boolean,
    ): Deferred<Boolean>? {
        val gameFolder = SettingsManager.gameFolder
        val gameFolderError = validateNuclearOptionGameFolder(gameFolder)
        if (gameFolderError != null || gameFolder == null) {
            reportNommError("Cannot install mod", gameFolderError ?: "The game folder is not configured.")
            return null
        }

        val bepinexFolder = File(gameFolder, "BepInEx")
        val bepinexInstall = if (isBepInExInstallationComplete(gameFolder)) {
            val bepinexFolderError = validateWritableDirectory(bepinexFolder)
            if (bepinexFolderError != null) {
                reportNommError("Cannot install mod", bepinexFolderError)
                return null
            }
            null
        } else {
            downloadBepInEx() ?: return null
        }

        val disabledTarget = try {
            resolveArchiveEntry(File(bepinexFolder, "disabledPlugins"), meta.id)
        } catch (e: SecurityException) {
            reportNommError("Cannot install mod", e.message ?: "Invalid mod id: ${meta.id}")
            return null
        }

        return Installer.install(
            modId = meta.id,
            url = url,
            hash = hash,
            gameFolder = gameFolder,
            dependencies = dependencies + listOfNotNull(bepinexInstall),
            onError = { error ->
                reportNommError("Could not install ${meta.id}", error.message ?: "See the terminal for details.")
            },
        ) { staging ->
            if (!isBepInExInstallationComplete(gameFolder)) error("BepInEx is not installed.")
            File(staging, "meta.json").writeText(json.encodeToString(meta))

            val installed = LocalMods.mods[meta.id]
            val enable = shouldEnable(installed)
            val addons = installed?.file?.let { installedFile ->
                val tracked = LocalMods.mods.values
                    .filter { it.artifact?.extends?.id == meta.id }
                    .mapNotNull { it.file }
                    .filter { it.startsWith(installedFile) }
                // Also preserve local/unidentified add-ons inside the mod's addons/ directory.
                val localInDir = File(installedFile, "addons").listFiles()?.toList().orEmpty()
                (tracked + localInDir).distinctBy { it.canonicalFile }
            }.orEmpty()

            try {
                Installer.replaceMod(
                    staging = staging,
                    target = updateTarget(installed, meta) ?: disabledTarget,
                    installed = installed?.file,
                    addons = addons,
                )
            } finally {
                LocalMods.loadInstalledModMetas()
            }

            LocalMods.mods[meta.id]?.run {
                if (enable) enable() else disable()
                giveNOSMRnommpack()
            }
        }
    }
}

/** An update stays where the old version is, so that the mod never has to be disabled and enabled again. */
internal fun updateTarget(installed: ModMeta?, update: ModMeta): File? {
    val file = installed?.file?.takeIf { it.isDirectory } ?: return null
    // Add-ons live inside the mod they extend.
    return file.takeIf { installed.artifact?.extends?.id == update.artifact?.extends?.id }
}

internal fun shouldEnableAfterInstall(
    wasInstalled: Boolean,
    wasEnabled: Boolean,
): Boolean = !wasInstalled || wasEnabled
