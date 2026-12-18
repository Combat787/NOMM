package com.combat.nomm

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import nuclearoptionmodmanager.composeapp.generated.resources.*
import org.jetbrains.compose.resources.painterResource

enum class GroupByType(val label: String) {
    NONE("None"),
    TAGS("Tags"),
    ENABLED("Enabled"),
    DISABLED("Disabled"),
    VERSION("Version Number"),
}

data class ListGroup<T>(
    val key: String,
    val title: String,
    val items: List<T>,
)

fun groupExtensions(
    mods: List<Extension>,
    groupBy: GroupByType,
    localMods: Map<String, ModMeta>,
): List<ListGroup<Extension>> {
    if (mods.isEmpty() || groupBy == GroupByType.NONE) return emptyList()

    return when (groupBy) {
        GroupByType.NONE -> emptyList()

        GroupByType.TAGS -> {
            val tagDisplayCounts = mutableMapOf<String, MutableMap<String, Int>>()
            val grouped = linkedMapOf<String, MutableList<Extension>>()
            val untagged = mutableListOf<Extension>()

            mods.forEach { ext ->
                val validTags = ext.tags.filter { normalizeTag(it) !in excludedTagFilters }
                if (validTags.isEmpty()) {
                    untagged.add(ext)
                } else {
                    val seenNormalized = mutableSetOf<String>()
                    validTags.forEach { rawTag ->
                        val normalized = normalizeTag(rawTag)
                        if (seenNormalized.add(normalized)) {
                            val counts = tagDisplayCounts.getOrPut(normalized) { mutableMapOf() }
                            counts[rawTag] = counts.getOrDefault(rawTag, 0) + 1
                            grouped.getOrPut(normalized) { mutableListOf() }.add(ext)
                        }
                    }
                }
            }

            val tagGroups = grouped.entries
                .sortedBy { it.key }
                .map { (normalized, list) ->
                    val bestLabel = tagDisplayCounts[normalized]
                        ?.maxByOrNull { it.value }
                        ?.key
                        ?.replaceFirstChar { it.uppercaseChar() }
                        ?: normalized.replaceFirstChar { it.uppercaseChar() }
                    ListGroup(
                        key = "tag:$normalized",
                        title = bestLabel,
                        items = list
                    )
                }

            if (untagged.isNotEmpty()) {
                tagGroups + ListGroup(
                    key = "tag:__untagged__",
                    title = "Untagged",
                    items = untagged
                )
            } else {
                tagGroups
            }
        }

        GroupByType.ENABLED, GroupByType.DISABLED -> {
            val enabledList = mutableListOf<Extension>()
            val disabledList = mutableListOf<Extension>()
            val notInstalledList = mutableListOf<Extension>()

            mods.forEach { ext ->
                when (localMods[ext.id]?.enabled) {
                    true -> enabledList.add(ext)
                    false -> disabledList.add(ext)
                    null -> notInstalledList.add(ext)
                }
            }

            val ordered = if (groupBy == GroupByType.ENABLED) {
                listOf(
                    Triple("status:enabled", "Enabled", enabledList),
                    Triple("status:disabled", "Disabled", disabledList),
                    Triple("status:not_installed", "Not Installed", notInstalledList),
                )
            } else {
                listOf(
                    Triple("status:disabled", "Disabled", disabledList),
                    Triple("status:enabled", "Enabled", enabledList),
                    Triple("status:not_installed", "Not Installed", notInstalledList),
                )
            }

            ordered.mapNotNull { (key, title, items) ->
                if (items.isEmpty()) null else ListGroup(key = key, title = title, items = items)
            }
        }

        GroupByType.VERSION -> {
            val byVersion = linkedMapOf<Version?, MutableList<Extension>>()
            mods.forEach { ext ->
                val rawGameVersion = localMods[ext.id]?.artifact?.gameVersion
                    ?: ext.artifacts.maxByOrNull { it.version }?.gameVersion
                val gameVersion = rawGameVersion?.let {
                    runCatching { Version.fromString(it) }.getOrNull()
                }
                byVersion.getOrPut(gameVersion) { mutableListOf() }.add(ext)
            }

            byVersion.entries
                .sortedWith(
                    compareBy<Map.Entry<Version?, MutableList<Extension>>> { it.key == null }
                        .thenByDescending { it.key }
                )
                .map { (version, items) ->
                    val label = version?.let { "Game v$it" } ?: "Unknown Game Version"
                    val key = version?.toString() ?: "__unknown__"
                    ListGroup(key = "ver:$key", title = label, items = items)
                }
        }
    }
}

@Composable
fun GroupByDropdownMenu(
    selectedGroupBy: GroupByType,
    onSelectGroupBy: (GroupByType) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Box(contentAlignment = Alignment.TopCenter) {
        Button(
            onClick = { expanded = true },
            modifier = Modifier
                .fillMaxHeight()
                .clip(MaterialTheme.shapes.small)
                .clipToBounds()
                .pointerHoverIcon(PointerIcon.Hand),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.secondary,
                contentColor = MaterialTheme.colorScheme.onSecondary,
            ),
            shape = MaterialTheme.shapes.small,
        ) {
            BadgedBox(
                badge = {
                    if (selectedGroupBy != GroupByType.NONE) {
                        Badge(
                            containerColor = MaterialTheme.colorScheme.onSecondary,
                            contentColor = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.offset(4.dp, (-4).dp)
                        ) {
                            Icon(
                                painter = painterResource(Res.drawable.check_24px),
                                contentDescription = null,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }
                }
            ) {
                Icon(
                    painter = painterResource(Res.drawable.group_sort_24px),
                    contentDescription = "Group By"
                )
            }
        }

        val contentColor = MaterialTheme.colorScheme.onSecondary
        val itemColors = MenuDefaults.itemColors(
            textColor = contentColor,
            leadingIconColor = contentColor,
            trailingIconColor = contentColor
        )

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = MaterialTheme.shapes.small,
            offset = DpOffset(x = 0.dp, y = 4.dp),
            containerColor = MaterialTheme.colorScheme.secondary,
        ) {
            GroupByType.entries.forEach { option ->
                val isSelected = selectedGroupBy == option
                DropdownMenuItem(
                    text = { Text(option.label) },
                    onClick = {
                        onSelectGroupBy(option)
                        expanded = false
                    },
                    trailingIcon = if (isSelected) {
                        {
                            Icon(
                                painter = painterResource(Res.drawable.check_24px),
                                contentDescription = null
                            )
                        }
                    } else null,
                    colors = itemColors,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                )
            }
        }
    }
}
