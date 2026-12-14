package com.combat.nomm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Compact storage overview shown at the top of the Library screen, breaking down total mod disk footprint
 * with a proportional segmented bar and an optional partial-download cache cleanup button.
 */
@Composable
fun LibraryFootprintCard(
    summary: ModFootprintSummary,
    modCount: Int,
    repoMods: Map<String, Extension>,
    canCleanPartialCache: Boolean,
    onCleanPartialCache: () -> Unit,
    onOpenMod: (String) -> Unit,
) {
    val topMods = remember(summary, repoMods) {
        summary.modSizes.entries
            .filter { it.value > 0L }
            .sortedByDescending { it.value }
            .take(4)
            .map { (id, bytes) -> Triple(id, repoMods[id]?.displayName ?: id, bytes) }
    }
    val topSum = remember(topMods) { topMods.sumOf { it.third } }
    val otherBytes = (summary.totalBytes - topSum).coerceAtLeast(0L)

    val segmentColors = listOf(
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.tertiary,
        MaterialTheme.colorScheme.secondary,
        MaterialTheme.colorScheme.primaryContainer,
    )
    val otherColor = MaterialTheme.colorScheme.outlineVariant

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "$modCount mod${if (modCount == 1) "" else "s"}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "•",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "${formatDiskSize(summary.totalBytes)} on disk",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                if (summary.partialDownloadsBytes > 0L) {
                    TooltipBox(
                        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                        state = rememberTooltipState(),
                        tooltip = {
                            PlainTooltip {
                                Text(
                                    text = if (canCleanPartialCache)
                                        "Remove incomplete downloads in .nomm/"
                                    else
                                        "Wait for active downloads to finish before clearing cache",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    ) {
                        TextButton(
                            onClick = onCleanPartialCache,
                            enabled = canCleanPartialCache,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(28.dp).pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text(
                                text = "Clean cache (${formatDiskSize(summary.partialDownloadsBytes)})",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }

            if (summary.totalBytes > 0L && topMods.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    topMods.forEachIndexed { idx, (_, _, bytes) ->
                        val weight = (bytes.toFloat() / summary.totalBytes).coerceAtLeast(0.02f)
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .weight(weight)
                                .background(segmentColors[idx % segmentColors.size])
                        )
                    }
                    if (otherBytes > 0L) {
                        val weight = (otherBytes.toFloat() / summary.totalBytes).coerceAtLeast(0.02f)
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .weight(weight)
                                .background(otherColor)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    topMods.forEachIndexed { idx, (id, name, bytes) ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.extraSmall)
                                .clickable { onOpenMod(id) }
                                .pointerHoverIcon(PointerIcon.Hand)
                                .padding(horizontal = 2.dp, vertical = 1.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(segmentColors[idx % segmentColors.size])
                            )
                            Text(
                                text = "$name (${formatDiskSize(bytes)})",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (otherBytes > 0L) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(otherColor)
                            )
                            Text(
                                text = "Other (${formatDiskSize(otherBytes)})",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Interactive visual dependency, parent-extension, add-on, and conflict tree for a mod.
 */
@Composable
fun DependencyGraphCard(
    graph: ModDependencyGraph,
    onOpenMod: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "DEPENDENCY GRAPH",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Black,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = buildString {
                            append(graph.rootDisplayName)
                            graph.targetVersion?.let { append(" v$it") }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (graph.activeConflictCount > 0) {
                        TagChip(
                            tag = "${graph.activeConflictCount} conflict${if (graph.activeConflictCount == 1) "" else "s"}",
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        )
                    }
                    if (graph.missingDependencyCount > 0) {
                        TagChip(
                            tag = "${graph.missingDependencyCount} missing",
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                    if (graph.activeConflictCount == 0 && graph.missingDependencyCount == 0 && !graph.isEmpty) {
                        TagChip(
                            tag = "All clear",
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                }
            }

            if (graph.isEmpty) {
                Text(
                    text = "Standalone mod — no parent frameworks, dependencies, add-ons, or conflicts.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                if (graph.extendsChain.isNotEmpty()) {
                    GraphSection(
                        title = "Extends (Parent Framework)",
                        nodes = graph.extendsChain,
                        onOpenMod = onOpenMod,
                    )
                }
                if (graph.dependencies.isNotEmpty()) {
                    GraphSection(
                        title = "Requires",
                        nodes = graph.dependencies,
                        onOpenMod = onOpenMod,
                    )
                }
                if (graph.incompatibilities.isNotEmpty()) {
                    GraphSection(
                        title = "Conflicts",
                        nodes = graph.incompatibilities,
                        onOpenMod = onOpenMod,
                        isConflictSection = true,
                    )
                }
                if (graph.dependents.isNotEmpty()) {
                    val previewDependents = graph.dependents.take(12)
                    val remaining = graph.dependents.size - previewDependents.size
                    GraphSection(
                        title = "Add-ons & Dependents (${graph.dependents.size})",
                        nodes = previewDependents,
                        onOpenMod = onOpenMod,
                    )
                    if (remaining > 0) {
                        Text(
                            text = "+$remaining more listed below",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 24.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GraphSection(
    title: String,
    nodes: List<DependencyTreeNode>,
    onOpenMod: (String) -> Unit,
    isConflictSection: Boolean = false,
) {
    val lineColor = if (isConflictSection) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
    } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = if (isConflictSection) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
        nodes.forEachIndexed { index, node ->
            DependencyTreeBranch(
                node = node,
                isLast = index == nodes.lastIndex,
                ancestorContinuations = emptyList(),
                lineColor = lineColor,
                onOpenMod = onOpenMod,
            )
        }
    }
}

@Composable
private fun DependencyTreeBranch(
    node: DependencyTreeNode,
    isLast: Boolean,
    ancestorContinuations: List<Boolean>,
    lineColor: Color,
    onOpenMod: (String) -> Unit,
) {
    val indentWidth = 22.dp

    Row(
        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Vertical continuation rails for ancestor levels.
        ancestorContinuations.forEach { hasMore ->
            Canvas(modifier = Modifier.width(indentWidth).fillMaxHeight()) {
                if (hasMore) {
                    val x = size.width / 2f
                    drawLine(
                        color = lineColor,
                        start = Offset(x, 0f),
                        end = Offset(x, size.height),
                        strokeWidth = 2f,
                        cap = StrokeCap.Round,
                    )
                }
            }
        }

        // Branch elbow (├─ or └─) connecting this node to its parent.
        Canvas(modifier = Modifier.width(indentWidth).fillMaxHeight()) {
            val midX = size.width / 2f
            val midY = size.height / 2f
            drawLine(
                color = lineColor,
                start = Offset(midX, 0f),
                end = Offset(midX, if (isLast) midY else size.height),
                strokeWidth = 2f,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = lineColor,
                start = Offset(midX, midY),
                end = Offset(size.width, midY),
                strokeWidth = 2f,
                cap = StrokeCap.Round,
            )
        }

        DependencyNodePill(node = node, onOpenMod = onOpenMod)
    }

    if (node.children.isNotEmpty()) {
        val nextAncestors = ancestorContinuations + !isLast
        node.children.forEachIndexed { index, child ->
            DependencyTreeBranch(
                node = child,
                isLast = index == node.children.lastIndex,
                ancestorContinuations = nextAncestors,
                lineColor = lineColor,
                onOpenMod = onOpenMod,
            )
        }
    }
}

@Composable
private fun DependencyNodePill(
    node: DependencyTreeNode,
    onOpenMod: (String) -> Unit,
) {
    val (bgColor, fgColor, borderColor, statusLabel) = when (node.status) {
        DependencyNodeStatus.INSTALLED_ENABLED -> Quad(
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f),
            "Enabled",
        )
        DependencyNodeStatus.INSTALLED_DISABLED -> Quad(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f),
            "Disabled",
        )
        DependencyNodeStatus.CONFLICT_ACTIVE -> Quad(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            MaterialTheme.colorScheme.error,
            "Active Conflict",
        )
        DependencyNodeStatus.CONFLICT_DISABLED -> Quad(
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
            MaterialTheme.colorScheme.outline,
            "Installed (Disabled)",
        )
        DependencyNodeStatus.MISSING -> {
            if (node.relation == DependencyRelation.INCOMPATIBLE_WITH) {
                Quad(
                    MaterialTheme.colorScheme.surfaceVariant,
                    MaterialTheme.colorScheme.onSurfaceVariant,
                    MaterialTheme.colorScheme.outlineVariant,
                    "Not Installed",
                )
            } else {
                Quad(
                    MaterialTheme.colorScheme.errorContainer,
                    MaterialTheme.colorScheme.onErrorContainer,
                    MaterialTheme.colorScheme.error.copy(alpha = 0.7f),
                    "Not Installed",
                )
            }
        }
    }

    val relationBadge = when (node.relation) {
        DependencyRelation.EXTENDS -> "extends"
        DependencyRelation.DEPENDS_ON -> "requires"
        DependencyRelation.INCOMPATIBLE_WITH -> "conflicts"
        DependencyRelation.EXTENDED_BY -> "add-on"
        DependencyRelation.REQUIRED_BY -> "dependent"
    }

    Surface(
        color = bgColor,
        contentColor = fgColor,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier
            .padding(vertical = 2.dp)
            .clip(MaterialTheme.shapes.small)
            .border(1.dp, borderColor, MaterialTheme.shapes.small)
            .thenIf(node.isInManifest) {
                clickable { onOpenMod(node.id) }.pointerHoverIcon(PointerIcon.Hand)
            },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = node.displayName,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Text(
                text = relationBadge,
                style = MaterialTheme.typography.labelSmall,
                color = fgColor.copy(alpha = 0.8f),
            )

            if (node.isCycle) {
                Text(
                    text = "(cycle)",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            val versionText = node.installedVersion?.let { "v$it" }
                ?: node.requestedVersions.firstOrNull()?.let { "v$it" }
            if (versionText != null) {
                Text(
                    text = versionText,
                    style = MaterialTheme.typography.labelSmall,
                    color = fgColor.copy(alpha = 0.8f),
                )
            }

            node.diskBytes?.takeIf { it > 0L }?.let { bytes ->
                Text(
                    text = formatDiskSize(bytes),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = fgColor.copy(alpha = 0.9f),
                )
            }

            Surface(
                color = fgColor.copy(alpha = 0.14f),
                shape = CircleShape,
            ) {
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                )
            }
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
