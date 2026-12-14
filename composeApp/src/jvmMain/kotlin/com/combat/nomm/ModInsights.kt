package com.combat.nomm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.Files
import java.util.*

data class ModFootprintSummary(
    val totalBytes: Long = 0L,
    val modSizes: Map<String, Long> = emptyMap(),
    val partialDownloadsBytes: Long = 0L,
)

enum class LibrarySortType(val label: String) {
    NAME("Name"),
    SIZE("Size"),
    STATUS("Enabled First"),
}

enum class DependencyRelation {
    EXTENDS,
    DEPENDS_ON,
    INCOMPATIBLE_WITH,
    EXTENDED_BY,
    REQUIRED_BY,
}

enum class DependencyNodeStatus {
    INSTALLED_ENABLED,
    INSTALLED_DISABLED,
    MISSING,
    CONFLICT_ACTIVE,
    CONFLICT_DISABLED,
}

data class DependencyTreeNode(
    val id: String,
    val displayName: String,
    val relation: DependencyRelation,
    val status: DependencyNodeStatus,
    val requestedVersions: List<Version> = emptyList(),
    val installedVersion: Version? = null,
    val diskBytes: Long? = null,
    val isInManifest: Boolean = false,
    val children: List<DependencyTreeNode> = emptyList(),
    val isCycle: Boolean = false,
)

data class ModDependencyGraph(
    val rootId: String,
    val rootDisplayName: String,
    val targetVersion: Version?,
    val extendsChain: List<DependencyTreeNode>,
    val dependencies: List<DependencyTreeNode>,
    val incompatibilities: List<DependencyTreeNode>,
    val dependents: List<DependencyTreeNode>,
) {
    val activeConflictCount: Int
        get() = incompatibilities.count { it.status == DependencyNodeStatus.CONFLICT_ACTIVE }

    val missingDependencyCount: Int
        get() = countMissing(extendsChain) + countMissing(dependencies)

    val isEmpty: Boolean
        get() = extendsChain.isEmpty() && dependencies.isEmpty() && incompatibilities.isEmpty() && dependents.isEmpty()

    private fun countMissing(nodes: List<DependencyTreeNode>): Int =
        nodes.sumOf { node ->
            val self = if (node.status == DependencyNodeStatus.MISSING) 1 else 0
            self + countMissing(node.children)
        }
}

object ModFootprintTracker {
    private var scanJob: Job? = null

    val summary: StateFlow<ModFootprintSummary>
        field = MutableStateFlow(ModFootprintSummary())

    fun refreshAsync(mods: Map<String, ModMeta>, gameFolder: File?) {
        val snapshot = mods.mapValues { it.value.file }
        scanJob?.cancel()
        scanJob = scope.launch(Dispatchers.IO) {
            summary.value = computeModFootprint(snapshot, gameFolder)
        }
    }
}

/**
 * Sums the file sizes under [file], skipping symbolic links so loops cannot hang or double-count.
 * When [excludeAddonsSubdir] is true, any direct `addons/` child directory is skipped so parent mods
 * (such as map frameworks) do not double-count add-ons installed inside them.
 */
internal fun calculateModDiskSize(file: File, excludeAddonsSubdir: Boolean = true): Long {
    if (!file.exists()) return 0L
    if (Files.isSymbolicLink(file.toPath())) return 0L
    if (file.isFile) return file.length()

    val addonsDir = if (excludeAddonsSubdir) File(file, "addons") else null
    var total = 0L
    val stack = ArrayDeque<File>()
    stack.addLast(file)

    while (stack.isNotEmpty()) {
        val current = stack.removeLast()
        val children = current.listFiles() ?: continue
        for (child in children) {
            if (Files.isSymbolicLink(child.toPath())) continue
            if (addonsDir != null && child == addonsDir && child.isDirectory) continue
            if (child.isDirectory) {
                stack.addLast(child)
            } else if (child.isFile) {
                total += child.length()
            }
        }
    }
    return total
}

internal fun calculatePartialDownloadsSize(gameFolder: File?): Long {
    val workDir = gameFolder?.let { File(it, ".nomm") } ?: return 0L
    if (!workDir.isDirectory) return 0L
    return calculateModDiskSize(workDir, excludeAddonsSubdir = false)
}

/** Deletes cached partial downloads inside `.nomm/` and returns the number of reclaimed bytes. */
internal fun clearPartialDownloadsCache(gameFolder: File?): Long {
    val workDir = gameFolder?.let { File(it, ".nomm") } ?: return 0L
    if (!workDir.isDirectory) return 0L
    val before = calculateModDiskSize(workDir, excludeAddonsSubdir = false)
    workDir.listFiles()?.forEach { entry ->
        if (entry.isFile && (entry.name.endsWith(".part") || entry.name.endsWith(".etag"))) {
            entry.delete()
        }
    }
    workDir.delete()
    val after = if (workDir.isDirectory) calculateModDiskSize(workDir, excludeAddonsSubdir = false) else 0L
    return (before - after).coerceAtLeast(0L)
}

internal fun computeModFootprint(
    modFiles: Map<String, File?>,
    gameFolder: File?,
): ModFootprintSummary {
    val sizes = LinkedHashMap<String, Long>(modFiles.size)
    var total = 0L
    modFiles.forEach { (id, file) ->
        if (id == "NOSMR") return@forEach
        val bytes = file?.let { calculateModDiskSize(it, excludeAddonsSubdir = true) } ?: 0L
        sizes[id] = bytes
        total += bytes
    }
    return ModFootprintSummary(
        totalBytes = total,
        modSizes = sizes,
        partialDownloadsBytes = calculatePartialDownloadsSize(gameFolder),
    )
}

internal fun sortLibraryMods(
    mods: List<Extension>,
    sortType: LibrarySortType,
    installedMods: Map<String, ModMeta>,
    modSizes: Map<String, Long>,
): List<Extension> = when (sortType) {
    LibrarySortType.NAME -> mods.sortedBy { it.displayName.lowercase(Locale.ROOT) }
    LibrarySortType.SIZE -> mods.sortedWith(
        compareByDescending<Extension> { modSizes[it.id] ?: 0L }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }
    )
    LibrarySortType.STATUS -> mods.sortedWith(
        compareByDescending<Extension> { installedMods[it.id]?.hasUpdate == true }
            .thenByDescending { installedMods[it.id]?.enabled == true }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }
    )
}

internal fun buildModDependencyGraph(
    mod: Extension,
    targetVersion: Version?,
    repoMods: Map<String, Extension>,
    installedMods: Map<String, ModMeta>,
    modSizes: Map<String, Long> = emptyMap(),
    maxDepth: Int = 5,
): ModDependencyGraph {
    val installedSelf = installedMods[mod.id]
    val artifact = targetVersion?.let { v -> mod.artifacts.find { it.version == v } }
        ?: installedSelf?.artifact
        ?: mod.artifacts.maxByOrNull { it.version }

    fun statusOf(id: String, isConflict: Boolean): DependencyNodeStatus {
        val local = installedMods[id]
        return when {
            isConflict && local?.enabled == true -> DependencyNodeStatus.CONFLICT_ACTIVE
            isConflict && local != null -> DependencyNodeStatus.CONFLICT_DISABLED
            isConflict -> DependencyNodeStatus.MISSING
            local == null -> DependencyNodeStatus.MISSING
            local.enabled == true -> DependencyNodeStatus.INSTALLED_ENABLED
            else -> DependencyNodeStatus.INSTALLED_DISABLED
        }
    }

    fun resolveArtifact(id: String, preferredVersion: Version? = null): Artifact? {
        val repoExt = repoMods[id]
        if (preferredVersion != null) {
            repoExt?.artifacts?.find { it.version == preferredVersion }?.let { return it }
        }
        return installedMods[id]?.artifact ?: repoExt?.artifacts?.maxByOrNull { it.version }
    }

    fun buildNode(
        id: String,
        relation: DependencyRelation,
        requestedVersions: List<Version>,
        visited: Set<String>,
        depth: Int,
        expandChildren: Boolean,
    ): DependencyTreeNode {
        val repoExt = repoMods[id]
        val local = installedMods[id]
        val displayName = repoExt?.displayName ?: id
        val isConflict = relation == DependencyRelation.INCOMPATIBLE_WITH

        if (id in visited) {
            return DependencyTreeNode(
                id = id,
                displayName = displayName,
                relation = relation,
                status = statusOf(id, isConflict),
                requestedVersions = requestedVersions,
                installedVersion = local?.artifact?.version,
                diskBytes = modSizes[id],
                isInManifest = repoExt != null,
                isCycle = true,
            )
        }

        val children = if (expandChildren && depth < maxDepth) {
            val childArtifact = resolveArtifact(id, requestedVersions.firstOrNull())
            val nextVisited = visited + id
            val childNodes = mutableListOf<DependencyTreeNode>()
            childArtifact?.extends?.let { parentRef ->
                childNodes += buildNode(
                    id = parentRef.id,
                    relation = DependencyRelation.EXTENDS,
                    requestedVersions = listOfNotNull(parentRef.version),
                    visited = nextVisited,
                    depth = depth + 1,
                    expandChildren = true,
                )
            }
            childArtifact?.dependencies?.groupBy { it.id }?.forEach { (depId, refs) ->
                childNodes += buildNode(
                    id = depId,
                    relation = DependencyRelation.DEPENDS_ON,
                    requestedVersions = refs.mapNotNull { it.version }.distinct(),
                    visited = nextVisited,
                    depth = depth + 1,
                    expandChildren = true,
                )
            }
            childNodes
        } else {
            emptyList()
        }

        return DependencyTreeNode(
            id = id,
            displayName = displayName,
            relation = relation,
            status = statusOf(id, isConflict),
            requestedVersions = requestedVersions,
            installedVersion = local?.artifact?.version,
            diskBytes = modSizes[id],
            isInManifest = repoExt != null,
            children = children,
        )
    }

    val rootVisited = setOf(mod.id)

    val extendsChain = artifact?.extends?.let { parentRef ->
        listOf(
            buildNode(
                id = parentRef.id,
                relation = DependencyRelation.EXTENDS,
                requestedVersions = listOfNotNull(parentRef.version),
                visited = rootVisited,
                depth = 1,
                expandChildren = true,
            )
        )
    } ?: emptyList()

    val dependencies = artifact?.dependencies
        ?.groupBy { it.id }
        ?.map { (depId, refs) ->
            buildNode(
                id = depId,
                relation = DependencyRelation.DEPENDS_ON,
                requestedVersions = refs.mapNotNull { it.version }.distinct(),
                visited = rootVisited,
                depth = 1,
                expandChildren = true,
            )
        } ?: emptyList()

    val conflictIds = LinkedHashMap<String, MutableList<Version>>()
    artifact?.incompatibilities?.forEach { ref ->
        conflictIds.getOrPut(ref.id) { mutableListOf() }.apply {
            ref.version?.let(::add)
        }
    }
    // Also surface reverse conflicts declared by other installed mods against this mod.
    installedMods.values.forEach { other ->
        if (other.id == mod.id) return@forEach
        val otherArtifact = other.artifact ?: repoMods[other.id]?.artifacts?.maxByOrNull { it.version }
        if (otherArtifact?.incompatibilities?.any { it.id == mod.id } == true) {
            conflictIds.getOrPut(other.id) { mutableListOf() }
        }
    }
    val incompatibilities = conflictIds.map { (conflictId, versions) ->
        buildNode(
            id = conflictId,
            relation = DependencyRelation.INCOMPATIBLE_WITH,
            requestedVersions = versions.distinct(),
            visited = rootVisited,
            depth = 1,
            expandChildren = false,
        )
    }

    val dependents = mutableListOf<DependencyTreeNode>()
    val seenDependents = mutableSetOf<String>()
    val candidateIds = (installedMods.keys + repoMods.keys).filter { it != mod.id && it != "NOSMR" }
    candidateIds.forEach { otherId ->
        val otherInstalled = installedMods[otherId]
        val otherRepo = repoMods[otherId]
        val matchingArtifacts = buildList {
            otherInstalled?.artifact?.let(::add)
            otherRepo?.artifacts?.let(::addAll)
        }
        val extendsSelf = matchingArtifacts.any { it.extends?.id == mod.id }
        val dependsOnSelf = matchingArtifacts.any { art -> art.dependencies.any { it.id == mod.id } }
        if ((extendsSelf || dependsOnSelf) && seenDependents.add(otherId)) {
            val relation = if (extendsSelf) DependencyRelation.EXTENDED_BY else DependencyRelation.REQUIRED_BY
            dependents += buildNode(
                id = otherId,
                relation = relation,
                requestedVersions = matchingArtifacts
                    .filter { it.extends?.id == mod.id || it.dependencies.any { d -> d.id == mod.id } }
                    .map { it.version }
                    .distinct()
                    .sortedDescending(),
                visited = rootVisited,
                depth = 1,
                expandChildren = false,
            )
        }
    }
    dependents.sortWith(
        compareByDescending<DependencyTreeNode> { it.status == DependencyNodeStatus.INSTALLED_ENABLED }
            .thenByDescending { it.status == DependencyNodeStatus.INSTALLED_DISABLED }
            .thenByDescending { it.relation == DependencyRelation.EXTENDED_BY }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }
    )

    return ModDependencyGraph(
        rootId = mod.id,
        rootDisplayName = mod.displayName,
        targetVersion = artifact?.version,
        extendsChain = extendsChain,
        dependencies = dependencies,
        incompatibilities = incompatibilities,
        dependents = dependents,
    )
}

internal fun formatDiskSize(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> "%.2f GB".format(Locale.ROOT, bytes / 1e9)
    bytes >= 1_000_000L -> "%.1f MB".format(Locale.ROOT, bytes / 1e6)
    bytes >= 1_000L -> "%.1f kB".format(Locale.ROOT, bytes / 1e3)
    else -> "$bytes B"
}
