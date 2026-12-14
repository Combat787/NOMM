package com.combat.nomm

import androidx.compose.foundation.background
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.ui.draganddrop.dragData
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.rememberWindowState
import com.combat.nomm.LocalMods.refresh
import com.combat.nomm.steamworker.runSteamWorker
import com.materialkolor.PaletteStyle
import dev.nucleusframework.application.NucleusBackend
import dev.nucleusframework.application.aotTraining
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.darkmodedetector.isSystemInDarkMode
import dev.nucleusframework.window.material.MaterialDecoratedWindow
import dev.nucleusframework.window.material.MaterialTitleBar
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.PlatformFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import nuclearoptionmodmanager.composeapp.generated.resources.Res
import nuclearoptionmodmanager.composeapp.generated.resources.iconpng
import org.jetbrains.compose.resources.painterResource
import java.io.File
import java.net.URI
import kotlin.io.path.toPath
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds


val LocalWindowState = compositionLocalOf<WindowState> { error("No WindowState provided") }


@OptIn(FlowPreview::class, ExperimentalComposeUiApi::class)
fun main(args: Array<String>) {

    if (args.contains("worker")) {
        runSteamWorker()
        return
    }
    val formattedArgs = args.map { arg ->
        val file = File(arg)
        if (file.exists()) "file:///" + file.toURI().toString().removePrefix("file:/") else arg
    }.toTypedArray()
    nucleusApplication(
        args = formattedArgs,
        backend = NucleusBackend.Tao,
        enableSingleInstance = true
    ) {
        aotTraining {}

        onDeepLink { uri ->
            LocalMods.importMods(
                PlatformFile(uri.toPath().toFile()))
        }

        LaunchedEffect(Unit) {
            initializeSevenZipNative()
            SettingsManager.gameFolder?.let { folder ->
                withContext(Dispatchers.IO) { Installer.cleanUpWorkDir(folder) }
            }
            val initialFile = args.firstOrNull()
            if (initialFile != null && (initialFile.endsWith(".nomm.json") || initialFile.endsWith(".nommpack"))) {
                LocalMods.importMods(PlatformFile(initialFile))
            }
            refresh()
        }

        FileKit.init("NOMM")
        val configuration by SettingsManager.config

        SetupCoil(NetworkClient.client)
        
        val useDarkTheme = when (
            configuration.theme) {
            Theme.DARK -> true
            Theme.LIGHT -> false
            else -> isSystemInDarkMode()
        }
        val windowState = rememberWindowState(placement = SettingsManager.config.value.placement)

        NOMMTheme(
            configuration.seedColorHSVColor.color,
            configuration.customScheme,
            configuration.primaryColorHSVColor.color,
            configuration.secondaryColorHSVColor.color,
            configuration.tertiaryColorHSVColor.color,
            configuration.neutralColorHSVColor.color,
            configuration.neutralVariantColorHSVColor.color,
            configuration.errorColorHSVColor.color,
            useDarkTheme,
            configuration.paletteStyle.let {
                if (it is PaletteStyle.Cmf && configuration.useSecondarySeedColor) {
                    PaletteStyle.Cmf(configuration.secondaryColorHSVColor.color)
                } else it
            },
            configuration.contrast
        ) {
            MaterialDecoratedWindow(
                onCloseRequest = {
                    runBlocking {
                        try {
                            withTimeout(5000.milliseconds) {
                                SettingsManager.updateConfig(SettingsManager.config.value.copy(placement = windowState.placement))
                                SettingsManager.saveConfig()
                                SettingsManager.saveCachedManifest()
                                SteamDiscovery.shutdown()
                            }
                        } catch (e: TimeoutCancellationException) {
                            Log.log("Shutdown timed out, force killing worker")
                            SteamDiscovery.forceKillWorker()
                        }
                    }
                    scope.coroutineContext[Job]?.cancel()
                    exitApplication()
                },
                title = "Nuclear Option Mod Manager | ${BuildKonfig.VERSION}",
                icon = painterResource(Res.drawable.iconpng),
                minimumSize = DpSize(800.dp, 600.dp),
                state = windowState,
            ) {
                LaunchedEffect(windowState) {
                    snapshotFlow { windowState }
                        .distinctUntilChanged()
                        .debounce(2.seconds)
                        .collect { state ->
                            SettingsManager.updateConfig(SettingsManager.config.value.copy(placement = state.placement))
                        }
                }
                LaunchedEffect(windowState) {
                    var suspendJob: Job? = null
                    var wasMinimized = false

                    snapshotFlow { windowState.isMinimized }
                        .distinctUntilChanged()
                        .collect { isMinimized ->
                            if (isMinimized && !wasMinimized) {
                                Log.log("Window minimized")
                                wasMinimized = true
                                suspendJob = this@LaunchedEffect.launch {
                                    delay(60.seconds)
                                    if (windowState.isMinimized && !SteamDiscovery.isGameRunning()) {
                                        Log.log("Suspending Steam worker due to minimization")
                                        SteamDiscovery.shutdown()
                                        SteamDiscovery.suspendedForMinimization = true
                                    }
                                }
                            } else if (!isMinimized && wasMinimized) {
                                Log.log("Window restored")
                                wasMinimized = false
                                suspendJob?.cancel()
                                suspendJob = null
                                if (SteamDiscovery.suspendedForMinimization
                                    && SettingsManager.config.value.steamworks
                                    && !SteamDiscovery.isGameRunning()
                                    && currentScreen.value == MainNavigation.Servers
                                ) {
                                    SteamDiscovery.suspendedForMinimization = false
                                    scope.launch { SteamDiscovery.init() }
                                }
                            }
                        }
                }
                LaunchedEffect(Unit) {
                    var screenSuspendJob: Job? = null
                    var wasOnServers = currentScreen.value == MainNavigation.Servers

                    currentScreen
                        .collect { screen ->
                            val isOnServers = screen == MainNavigation.Servers
                            if (!isOnServers && wasOnServers) {
                                Log.log("Navigated away from Servers")
                                wasOnServers = false
                                screenSuspendJob = this@LaunchedEffect.launch {
                                    delay(10.seconds)
                                    if (currentScreen.value != MainNavigation.Servers
                                        && !SteamDiscovery.isGameRunning()
                                        && !windowState.isMinimized
                                    ) {
                                        Log.log("Suspending Steam worker due to screen change")
                                        SteamDiscovery.shutdown()
                                        SteamDiscovery.suspendedForMinimization = true
                                    }
                                }
                            } else if (isOnServers && !wasOnServers) {
                                Log.log("Navigated to Servers")
                                wasOnServers = true
                                screenSuspendJob?.cancel()
                                screenSuspendJob = null
                                if (SteamDiscovery.suspendedForMinimization
                                    && SettingsManager.config.value.steamworks
                                    && !SteamDiscovery.isGameRunning()
                                    && !windowState.isMinimized
                                ) {
                                    SteamDiscovery.suspendedForMinimization = false
                                    scope.launch { SteamDiscovery.init() }
                                }
                            }
                        }
                }
                MaterialTitleBar(
                    backgroundContent = {
                        Column {
                            Box(Modifier.background(MaterialTheme.colorScheme.surfaceContainer).fillMaxSize())
                            HorizontalDivider(modifier = Modifier.fillMaxWidth(), thickness = Dp.Hairline)
                        }
                    },
                ) {
                    Icon(
                        painter = painterResource(Res.drawable.iconpng),
                        contentDescription = null,
                        modifier = Modifier.padding(start = 8.dp).size(24.dp).align(Alignment.CenterHorizontally),
                        tint = Color.Unspecified
                    )
                    Spacer(Modifier.width(16.dp))
                    Text(
                        title,
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                CompositionLocalProvider(LocalWindowState provides windowState) {


                    Surface(
                        modifier = Modifier.fillMaxSize()
                            .dragAndDropTarget({ it.dragData() is DragData.FilesList }, remember {
                                object : DragAndDropTarget {
                                    override fun onDrop(event: DragAndDropEvent): Boolean {
                                        val data = event.dragData()
                                        if (data is DragData.FilesList) {
                                            LocalMods.addFilesToPlugins(
                                                data.readFiles().map { file -> File(URI(file)) })
                                            return true
                                        }
                                        return false
                                    }
                                }
                            })
                    ) {
                        App()
                    }
                }
            }
        }
    }
}