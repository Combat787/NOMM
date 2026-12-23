package com.combat.nomm

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.nucleusframework.updater.NucleusUpdater
import dev.nucleusframework.updater.UpdateEvent
import dev.nucleusframework.updater.UpdateInfo
import dev.nucleusframework.updater.UpdateResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import java.awt.datatransfer.StringSelection
import kotlin.coroutines.resume

@Composable
fun LaunchOptionDialog(onDismiss: () -> Unit, onCopy: (String) -> Unit) {
    val command = "WINEDLLOVERRIDES=\"winhttp.dll=n,b\" %command%"

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
        title = { Text("Required Launch Options") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("To make BepInEx work on Linux, add this to the Steam Launch Options:")
                Surface(
                    onClick = { onCopy(command) },
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Text(
                        text = command,
                        modifier = Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
    )
}

internal fun <T> dismissCriticalEntry(
    entries: MutableList<Triple<AnnotatedString, AnnotatedString, T?>>,
    entry: Triple<AnnotatedString, AnnotatedString, T?>,
    onRemoved: (T) -> Unit,
): Boolean {
    val index = entries.indexOfLast { it === entry }
    if (index < 0) return false
    entries.removeAt(index).third?.let(onRemoved)
    return true
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
fun Dialogs() {
    val clipboard = LocalClipboard.current

    val launchOptionDialog by RepoMods.launchOptionDialog.collectAsState()


    if (launchOptionDialog) {
        LaunchOptionDialog(
            onDismiss = { RepoMods.launchOptionDialog.value = false },
            onCopy = { text ->
                scope.launch {
                    clipboard.setClipEntry(ClipEntry(StringSelection(text)))
                }
            }
        )
    }

    var postUpdateEvent by remember { mutableStateOf<UpdateEvent?>(null) }

    LaunchedEffect(Unit) {

        postUpdateEvent = updater.consumeUpdateEvent()
        postUpdateEvent?.let { event ->
            SettingsManager.criticalInformation.add(
                Triple(
                    buildAnnotatedString {
                        append("Updated from ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append(event.previousVersion)
                        }
                        append(" to ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append(event.newVersion)
                        }
                    },
                    changelogsAnnotatedString(),
                    null
                )
            )
        }
        checkForUpdate()
        //postUpdateEvent = UpdateEvent(
        //    "0.0",
        //    "1.0",
        //    UpdateLevel.MAJOR
        //)
    }


    SettingsManager.criticalInformation.lastOrNull()?.let { entry ->
        CriticalDialog(entry.first, entry.second) {
            dismissCriticalEntry(SettingsManager.criticalInformation, entry) { it.resume(Unit) }
        }
    }



    SettingsManager.availableUpdateInfo?.let { info ->
        val onDismiss = { SettingsManager.availableUpdateInfo = null }
        if (requiresManualWindowsUpdate()) {
            ManualUpdateDialog(info = info, onDismiss = onDismiss)
        } else {
            UpdateDialog(info = info, updater = updater, onDismiss = onDismiss)
        }
    }

}


suspend fun checkForUpdate() {
    val result = updater.checkForUpdates()
    if (result is UpdateResult.Available) {
        SettingsManager.availableUpdateInfo = result.info
    }
}

@Composable
fun ManualUpdateDialog(
    info: UpdateInfo,
    onDismiss: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Update ${info.version} Available",
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Text(
                text = "Automatic updates are not available for the Windows portable or ZIP version. " +
                        "Download the latest release from GitHub and replace the current NOMM files.",
                style = MaterialTheme.typography.bodyLarge,
            )
        },
        confirmButton = {
            Button(onClick = {
                uriHandler.openUri(NOMM_LATEST_RELEASE_URL)
                onDismiss()
            }) {
                Text("Take me there!")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Later")
            }
        },
    )
}

@Composable
fun UpdateDialog(
    info: UpdateInfo,
    updater: NucleusUpdater,
    onDismiss: () -> Unit,
) {
    var progress by remember { mutableDoubleStateOf(0.0) }
    var isDownloading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = {
            if (!isDownloading) {
                onDismiss()
            }
        },
        title = {
            Text(
                text = "Update ${info.version} Available",
                style = MaterialTheme.typography.headlineSmall
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isDownloading) {
                    LinearProgressIndicator(
                        progress = { (progress / 100.0).toFloat() },
                        modifier = Modifier.fillMaxWidth().height(32.dp),
                        strokeCap = StrokeCap.Round
                    )
                    Text(
                        text = "${progress.toInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !isDownloading,
                onClick = {
                    isDownloading = true
                    scope.launch {
                        try {
                            updater.downloadUpdate(info)
                                .flowOn(Dispatchers.IO)
                                .collect { downloadProgress ->
                                    progress = downloadProgress.percent

                                    downloadProgress.file?.let { installerFile ->
                                        updater.installAndRestart(installerFile)
                                    }
                                }
                        } catch (_: Exception) {
                            isDownloading = false
                        }
                    }
                }
            ) {
                Text(if (isDownloading) "Downloading..." else "Download & Install")
            }
        },
        dismissButton = {
            if (!isDownloading) {
                TextButton(onClick = {
                    onDismiss()
                }) {
                    Text("Later")
                }
            }
        }
    )
}

@Composable
fun CriticalDialog(criticalInformation: AnnotatedString, additional: AnnotatedString, onDismiss: () -> Unit) {
    val isModUpdateDialog = criticalInformation.contains("Available Mod Update")
    var dismissed by remember(criticalInformation, additional) { mutableStateOf(false) }
    val dismissOnce = {
        if (!dismissed) {
            dismissed = true
            onDismiss()
        }
    }

    AlertDialog(
        modifier = Modifier
            .fillMaxWidth(0.85f)
            .fillMaxHeight(0.85f),
        onDismissRequest = dismissOnce,
        title = {
            Text(
                text = criticalInformation,
                style = MaterialTheme.typography.headlineSmall
            )
        },
        text = {
            val state = rememberScrollState()

            val isScrollable by remember {
                derivedStateOf { state.maxValue > 0 }
            }

            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(state)
                ) {
                    SelectionContainer {
                        Text(
                            text = additional,
                            style = MaterialTheme.typography.bodyLarge
                        )
                    }
                }

                if (isScrollable) {
                    VerticalScrollbar(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(8.dp)
                            .padding(vertical = 8.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        adapter = rememberScrollbarAdapter(state),
                        style = defaultScrollbarStyle().copy(
                            unhoverColor = MaterialTheme.colorScheme.outline,
                            hoverColor = MaterialTheme.colorScheme.primary,
                            thickness = 8.dp,
                            shape = CircleShape
                        )
                    )
                }
            }
        },
        confirmButton = {
            if (isModUpdateDialog) {
                Button(onClick = {
                    if (!dismissed) {
                        dismissed = true
                        LocalMods.updateAll()
                        onDismiss()
                    }
                }) {
                    Text("Update All")
                }
            }
            TextButton(onClick = dismissOnce) {
                Text("Dismiss")
            }
        }
    )
}