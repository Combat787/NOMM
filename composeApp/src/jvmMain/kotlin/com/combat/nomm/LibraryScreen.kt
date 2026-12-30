package com.combat.nomm

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import nuclearoptionmodmanager.composeapp.generated.resources.*
import org.jetbrains.compose.resources.painterResource

@Composable
fun LibraryScreen(
    onOpenMod: (String) -> Unit,
) {
    val repoMods by RepoMods.mods.collectAsState()
    val cachedManifest by SettingsManager.cachedManifest

    var menuExpanded by remember { mutableStateOf(false) }

    val sourceMods = remember(LocalMods.mods, repoMods, cachedManifest) {
        LocalMods.mods.values.filter { it.id != "NOSMR" }.map { modMeta ->
            repoMods[modMeta.id]
                ?: cachedManifest.manifest.find { it.id == modMeta.id } ?: Extension(
                    id = modMeta.id,
                    displayName = modMeta.id,
                    description = "",
                    tags = emptyList(),
                    urls = emptyList(),
                    authors = emptyList(),
                    artifacts = emptyList()
                )
        }
    }

    // LocalMods.mods is updated in place, so derivedStateOf is needed to notice mods being toggled.
    val visibleMods by remember(sourceMods) {
        derivedStateOf {
            if (ModsSearch.showEnabledOnly) sourceMods.filterEnabled(LocalMods.mods) else sourceMods
        }
    }

    val filteredMods = rememberFilteredExtensions(visibleMods, ModsSearch.query, ModsSearch.selectedFilterTags)

    

    ListScreen(
        items = filteredMods,
        key = { it.id },
        query = ModsSearch.query,
        onQueryChange = { ModsSearch.query = it },
        placeholder = "Search mods...",
        emptyMessage = when {
            !ModsSearch.showEnabledOnly -> "Nothing here. huh"
            visibleMods.isEmpty() -> "No enabled mods"
            else -> "No matching enabled mods"
        },
        buttons = {

            TagFilterDropdownMenu(filteredMods)
            EnabledOnlyButton()
            Box(contentAlignment = Alignment.TopCenter) {
                Button(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.fillMaxHeight().pointerHoverIcon(PointerIcon.Hand),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.secondary,
                        contentColor = MaterialTheme.colorScheme.onSecondary,
                    ),
                    shape = MaterialTheme.shapes.small,
                ) {
                    Icon(
                        painterResource(Res.drawable.more_vert_24px), contentDescription = "Options"
                    )
                }
                val contentColor = MaterialTheme.colorScheme.onSecondary
                val itemColors =
                    MenuDefaults.itemColors(textColor = contentColor, leadingIconColor = contentColor)
                DropdownMenu(
                    shape = MaterialTheme.shapes.small,
                    offset = DpOffset(x = 0.dp, y = 4.dp),
                    containerColor = MaterialTheme.colorScheme.secondary,
                    expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    DropdownMenuItem(
                        text = { Text("Export Modpack") },
                        onClick = {
                            menuExpanded = false
                            LocalMods.exportMods()
                        },
                        leadingIcon = { Icon(painterResource(Res.drawable.file_export_24px), null) },
                        colors = itemColors,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    )
                    DropdownMenuItem(
                        text = { Text("Import Modpack") }, onClick = {
                            menuExpanded = false
                            LocalMods.importMods()
                        }, leadingIcon = { Icon(painterResource(Res.drawable.file_open_24px), null) },
                        colors = itemColors,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    )
                    DropdownMenuItem(
                        text = { Text("Add from File") }, onClick = {
                            menuExpanded = false
                            LocalMods.addFromFile()
                        }, leadingIcon = { Icon(painterResource(Res.drawable.folder_open_24px), null) },
                        colors = itemColors,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    )
                    DropdownMenuItem(
                        text = { Text("Enable all Mods") }, onClick = {
                            menuExpanded = false
                            LocalMods.enableAll()
                        }, leadingIcon = {
                            BadgedBox(
                                badge = {
                                    Icon(
                                        painterResource(Res.drawable.check_24px),
                                        null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            ) {
                                Icon(painterResource(Res.drawable.newsstand_24px), null)
                            }

                        },
                        colors = itemColors,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    )
                    DropdownMenuItem(
                        text = { Text("Disable all Mods") }, onClick = {
                            menuExpanded = false
                            LocalMods.disableAll()
                        }, leadingIcon = {
                            BadgedBox(
                                badge = {
                                    Icon(
                                        painterResource(Res.drawable.close_24px),
                                        null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            ) {
                                Icon(painterResource(Res.drawable.newsstand_24px), null)
                            }
                        },
                        colors = itemColors,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    )
                    DropdownMenuItem(
                        text = { Text("Update all Mods") }, onClick = {
                            menuExpanded = false
                            LocalMods.updateAll()
                        }, leadingIcon = {
                            BadgedBox(
                                badge = {
                                    Icon(
                                        painterResource(Res.drawable.refresh_24px),
                                        null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            ) {
                                Icon(painterResource(Res.drawable.newsstand_24px), null)
                            }
                        },
                        colors = itemColors,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    )
										DropdownMenuItem(
                        text = { Text("Uninstall all Mods") }, onClick = {
                            menuExpanded = false
                            LocalMods.uninstallAll()
                        }, leadingIcon = {
                            BadgedBox(
                                badge = {
                                    Icon(
                                        painterResource(Res.drawable.delete_24px),
                                        null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            ) {
                                Icon(painterResource(Res.drawable.newsstand_24px), null)
                            }
                        },
                        colors = itemColors,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    )
                }
            }
            Button(
                onClick = { LocalMods.refresh() },
                modifier = Modifier.fillMaxHeight().pointerHoverIcon(PointerIcon.Hand),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary,
                ),
                shape = MaterialTheme.shapes.small,
            ) {
                Icon(
                    painterResource(Res.drawable.refresh_24px),
                    null,
                )
            }
        }
    ) { ext ->
        ModItem(mod = ext, onClick = { onOpenMod(ext.id) })
    }
}

@Composable
private fun EnabledOnlyButton() {
    val isActive = ModsSearch.showEnabledOnly

    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        modifier = Modifier.fillMaxHeight().clip(MaterialTheme.shapes.small),
        state = rememberTooltipState(),
        tooltip = {
            PlainTooltip(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
            ) {
                Text("Enabled only", style = MaterialTheme.typography.labelMedium)
            }
        }
    ) {
        Button(
            onClick = { ModsSearch.showEnabledOnly = !isActive },
            modifier = Modifier.fillMaxHeight().pointerHoverIcon(PointerIcon.Hand),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
                contentColor = if (isActive) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondary,
            ),
            shape = MaterialTheme.shapes.small,
        ) {
            Icon(painterResource(Res.drawable.check_24px), contentDescription = "Enabled only")
        }
    }
}
