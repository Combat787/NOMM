package com.combat.nomm

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import nuclearoptionmodmanager.composeapp.generated.resources.*
import org.jetbrains.compose.resources.painterResource

object ModPresetsManager {
    fun currentEnabledModIds(localMods: Map<String, ModMeta> = LocalMods.mods): Set<String> {
        return localMods.values
            .filter { it.enabled == true && it.id !in LocalMods.protectedIds }
            .map { it.id }
            .toSet()
    }

    fun savePreset(name: String, enabledModIds: Set<String> = currentEnabledModIds()) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return

        val currentConfig = SettingsManager.config.value
        val existingIndex = currentConfig.modPresets.indexOfFirst { it.name.equals(trimmed, ignoreCase = true) }
        val newPreset = ModPreset(name = trimmed, enabledModIds = enabledModIds)

        val updatedPresets = if (existingIndex >= 0) {
            currentConfig.modPresets.toMutableList().apply { set(existingIndex, newPreset) }
        } else {
            currentConfig.modPresets + newPreset
        }

        SettingsManager.updateConfig(
            currentConfig.copy(
                modPresets = updatedPresets,
                activePresetName = trimmed,
            )
        )
    }

    fun applyPreset(preset: ModPreset) {
        val snapshot = LocalMods.mods.values.toList()
        snapshot.forEach { meta ->
            if (meta.id in LocalMods.protectedIds) return@forEach
            if (meta.id in preset.enabledModIds) {
                meta.enable()
            } else {
                meta.disable()
            }
        }
        val currentConfig = SettingsManager.config.value
        SettingsManager.updateConfig(currentConfig.copy(activePresetName = preset.name))
    }

    fun deletePreset(name: String) {
        val currentConfig = SettingsManager.config.value
        val updatedPresets = currentConfig.modPresets.filterNot { it.name == name }
        val updatedActive = if (currentConfig.activePresetName == name) null else currentConfig.activePresetName
        SettingsManager.updateConfig(
            currentConfig.copy(
                modPresets = updatedPresets,
                activePresetName = updatedActive,
            )
        )
    }

    fun renamePreset(oldName: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        val currentConfig = SettingsManager.config.value
        if (currentConfig.modPresets.any { it.name.equals(trimmed, ignoreCase = true) && it.name != oldName }) {
            return
        }
        val updatedPresets = currentConfig.modPresets.map { preset ->
            if (preset.name == oldName) preset.copy(name = trimmed) else preset
        }
        val updatedActive = if (currentConfig.activePresetName == oldName) trimmed else currentConfig.activePresetName
        SettingsManager.updateConfig(
            currentConfig.copy(
                modPresets = updatedPresets,
                activePresetName = updatedActive,
            )
        )
    }

    fun isModified(preset: ModPreset, localMods: Map<String, ModMeta> = LocalMods.mods): Boolean {
        val installedNonProtected = localMods.keys.filterNot { it in LocalMods.protectedIds }.toSet()
        val expectedInstalled = preset.enabledModIds.intersect(installedNonProtected)
        return currentEnabledModIds(localMods) != expectedInstalled
    }
}

@Composable
fun ModPresetsButton() {
    val config by SettingsManager.config
    val presets = config.modPresets
    val activePresetName = config.activePresetName

    var menuExpanded by remember { mutableStateOf(false) }
    var showSaveDialog by remember { mutableStateOf(false) }
    var showManageDialog by remember { mutableStateOf(false) }

    Box(contentAlignment = Alignment.TopCenter) {
        Button(
            onClick = { menuExpanded = true },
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
                    if (activePresetName != null && presets.any { it.name == activePresetName }) {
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
                    painter = painterResource(Res.drawable.presets_24px),
                    contentDescription = "Mod Presets"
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
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            shape = MaterialTheme.shapes.small,
            offset = DpOffset(x = 0.dp, y = 4.dp),
            containerColor = MaterialTheme.colorScheme.secondary,
        ) {
            DropdownMenuItem(
                text = { Text("Save Current as Preset...") },
                onClick = {
                    menuExpanded = false
                    showSaveDialog = true
                },
                leadingIcon = { Icon(painterResource(Res.drawable.add_24px), null) },
                colors = itemColors,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            )
            DropdownMenuItem(
                text = { Text("Manage Presets...") },
                onClick = {
                    menuExpanded = false
                    showManageDialog = true
                },
                leadingIcon = { Icon(painterResource(Res.drawable.list_24px), null) },
                colors = itemColors,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            )

            if (presets.isNotEmpty()) {
                HorizontalDivider(
                    color = contentColor.copy(alpha = 0.2f),
                    modifier = Modifier.padding(vertical = 4.dp)
                )
                presets.forEach { preset ->
                    val isActive = preset.name == activePresetName
                    val isModified = isActive && ModPresetsManager.isModified(preset, LocalMods.mods)
                    DropdownMenuItem(
                        text = {
                            val suffix = if (isModified) " (Modified)" else ""
                            Text("${preset.name}$suffix", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        onClick = {
                            menuExpanded = false
                            ModPresetsManager.applyPreset(preset)
                        },
                        trailingIcon = if (isActive) {
                            { Icon(painterResource(Res.drawable.check_24px), null) }
                        } else {
                            {
                                Text(
                                    preset.enabledModIds.size.toString(),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        },
                        colors = itemColors,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    )
                }
            }
        }
    }

    if (showSaveDialog) {
        SavePresetDialog(
            initialName = activePresetName ?: "",
            enabledCount = ModPresetsManager.currentEnabledModIds().size,
            onDismiss = { showSaveDialog = false },
            onSave = { name ->
                ModPresetsManager.savePreset(name)
                showSaveDialog = false
            }
        )
    }

    if (showManageDialog) {
        ManagePresetsDialog(
            onDismiss = { showManageDialog = false }
        )
    }
}

@Composable
private fun SavePresetDialog(
    initialName: String,
    enabledCount: Int,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    val trimmed = name.trim()
    val existing = SettingsManager.config.value.modPresets.any { it.name.equals(trimmed, ignoreCase = true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save Mod Preset") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Saves your $enabledCount currently enabled mod(s) into a preset.",
                    style = MaterialTheme.typography.bodyMedium
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Preset Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (existing && trimmed.isNotEmpty()) {
                    Text(
                        text = "A preset named \"$trimmed\" already exists and will be overwritten.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(trimmed) },
                enabled = trimmed.isNotEmpty()
            ) {
                Text(if (existing) "Overwrite" else "Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun ManagePresetsDialog(
    onDismiss: () -> Unit,
) {
    val config by SettingsManager.config
    val presets = config.modPresets
    val activePresetName = config.activePresetName
    var renamingPreset by remember { mutableStateOf<ModPreset?>(null) }
    var renameText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Manage Mod Presets") },
        text = {
            if (presets.isEmpty()) {
                Text(
                    text = "No presets saved yet. Use \"Save Current as Preset...\" to create one.",
                    style = MaterialTheme.typography.bodyMedium
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(presets, key = { it.name }) { preset ->
                        val isActive = preset.name == activePresetName
                        val isModified = isActive && ModPresetsManager.isModified(preset, LocalMods.mods)
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = if (isActive) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = preset.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val statusText = when {
                                        isModified -> "${preset.enabledModIds.size} mods · Active (Modified)"
                                        isActive -> "${preset.enabledModIds.size} mods · Active"
                                        else -> "${preset.enabledModIds.size} mods"
                                    }
                                    Text(
                                        text = statusText,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }

                                TextButton(onClick = { ModPresetsManager.applyPreset(preset) }) {
                                    Text("Apply")
                                }
                                TextButton(onClick = { ModPresetsManager.savePreset(preset.name) }) {
                                    Text("Update")
                                }
                                IconButton(onClick = {
                                    renamingPreset = preset
                                    renameText = preset.name
                                }) {
                                    Icon(
                                        painter = painterResource(Res.drawable.style_24px),
                                        contentDescription = "Rename Preset"
                                    )
                                }
                                IconButton(onClick = { ModPresetsManager.deletePreset(preset.name) }) {
                                    Icon(
                                        painter = painterResource(Res.drawable.delete_24px),
                                        contentDescription = "Delete Preset"
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )

    renamingPreset?.let { target ->
        val trimmed = renameText.trim()
        val duplicate = presets.any { it.name.equals(trimmed, ignoreCase = true) && it.name != target.name }
        AlertDialog(
            onDismissRequest = { renamingPreset = null },
            title = { Text("Rename Preset") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("New Name") },
                    singleLine = true,
                    isError = duplicate,
                    supportingText = if (duplicate) {
                        { Text("A preset with this name already exists.") }
                    } else null,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        ModPresetsManager.renamePreset(target.name, trimmed)
                        renamingPreset = null
                    },
                    enabled = trimmed.isNotEmpty() && !duplicate
                ) {
                    Text("Rename")
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingPreset = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}
