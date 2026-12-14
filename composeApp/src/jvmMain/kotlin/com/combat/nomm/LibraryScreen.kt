package com.combat.nomm

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import nuclearoptionmodmanager.composeapp.generated.resources.*
import org.jetbrains.compose.resources.painterResource

@Composable
fun LibraryScreen(
    onOpenMod: (String) -> Unit,
) {
    val repoMods by RepoMods.mods.collectAsState()
    val cachedManifest by SettingsManager.cachedManifest
    val footprint by ModFootprintTracker.summary.collectAsState()
    val installStatuses by Installer.installStatuses.collectAsState()
    val bepinexStatus by Installer.bepinexStatus.collectAsState()

    var menuExpanded by remember { mutableStateOf(false) }
    var sortExpanded by remember { mutableStateOf(false) }
    var sortBy by remember { mutableStateOf(LibrarySortType.NAME) }

    val installedSnapshot = LocalMods.mods.toMap()

    LaunchedEffect(installedSnapshot.keys) {
        ModFootprintTracker.refreshAsync(installedSnapshot, SettingsManager.gameFolder)
    }

    val sourceMods = remember(installedSnapshot, repoMods, cachedManifest) {
        installedSnapshot.values.filter { it.id != "NOSMR" }.map { modMeta ->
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

    val filteredMods = rememberFilteredExtensions(sourceMods, ModsSearch.query, ModsSearch.selectedFilterTags)
    val sortedMods = remember(filteredMods, sortBy, footprint.modSizes, installedSnapshot) {
        sortLibraryMods(filteredMods, sortBy, installedSnapshot, footprint.modSizes)
    }

    ListScreen(
        items = sortedMods,
        key = { it.id },
        query = ModsSearch.query,
        onQueryChange = { ModsSearch.query = it },
        placeholder = "Search mods...",
        emptyMessage = "Nothing here. huh",
        headerContent = if (sourceMods.isNotEmpty() || footprint.partialDownloadsBytes > 0L) {
            {
                LibraryFootprintCard(
                    summary = footprint,
                    modCount = sourceMods.size,
                    repoMods = repoMods,
                    canCleanPartialCache = installStatuses.isEmpty() && bepinexStatus == null,
                    onCleanPartialCache = {
                        scope.launch(Dispatchers.IO) {
                            clearPartialDownloadsCache(SettingsManager.gameFolder)
                            ModFootprintTracker.refreshAsync(LocalMods.mods, SettingsManager.gameFolder)
                        }
                    },
                    onOpenMod = onOpenMod,
                )
            }
        } else null,
        buttons = {
            Box(contentAlignment = Alignment.TopCenter) {
                Button(
                    onClick = { sortExpanded = true },
                    modifier = Modifier.fillMaxHeight().pointerHoverIcon(PointerIcon.Hand),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.secondary,
                        contentColor = MaterialTheme.colorScheme.onSecondary,
                    ),
                    shape = MaterialTheme.shapes.small,
                ) {
                    Icon(
                        painterResource(Res.drawable.filter_list_24px),
                        contentDescription = "Sort mods",
                    )
                }
                val contentColor = MaterialTheme.colorScheme.onSecondary
                val sortItemColors = MenuDefaults.itemColors(
                    textColor = contentColor,
                    leadingIconColor = contentColor,
                    trailingIconColor = contentColor,
                )
                DropdownMenu(
                    shape = MaterialTheme.shapes.small,
                    offset = DpOffset(x = 0.dp, y = 4.dp),
                    containerColor = MaterialTheme.colorScheme.secondary,
                    expanded = sortExpanded,
                    onDismissRequest = { sortExpanded = false },
                ) {
                    LibrarySortType.entries.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(option.label) },
                            onClick = {
                                sortBy = option
                                sortExpanded = false
                            },
                            trailingIcon = if (sortBy == option) {
                                { Icon(painterResource(Res.drawable.check_24px), null) }
                            } else null,
                            colors = sortItemColors,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        )
                    }
                }
            }

            TagFilterDropdownMenu(filteredMods)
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
