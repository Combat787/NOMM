package com.combat.nomm

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class InstallerTest {
    private val root = Files.createTempDirectory("nomm-install-test-").toFile()
    private val workDir = File(root, "work").apply { mkdirs() }
    private val staging = File(workDir, "staging").apply { mkdirs() }

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun File.tree() = walkTopDown().filter { it.isFile }
        .associate { it.relativeTo(this).invariantSeparatorsPath to it.readText() }

    private fun zipBytes(vararg entries: Pair<String, String>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, body) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun withZipServer(bytes: ByteArray, block: (url: String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/mod.zip") { exchange ->
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/mod.zip")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `an update replaces old files and keeps add-ons`() {
        val mod = File(root, "plugins/Maps")
        File(mod, "old.dll").apply { parentFile.mkdirs() }.writeText("old")
        val addon = File(mod, "addons/Korea").apply { mkdirs() }
        File(addon, "map.bin").writeText("map")
        File(staging, "new.dll").writeText("new")

        Installer.replaceMod(staging, target = mod, installed = mod, addons = listOf(addon))

        assertEquals(mapOf("new.dll" to "new", "addons/Korea/map.bin" to "map"), mod.tree())
        assertEquals(emptyList(), workDir.list()?.toList())
    }

    @Test
    fun `a failed update restores the old version and its add-ons`() {
        val mod = File(root, "plugins/Maps")
        File(mod, "old.dll").apply { parentFile.mkdirs() }.writeText("old")
        val addon = File(mod, "addons/Korea").apply { mkdirs() }
        File(addon, "map.bin").writeText("map")
        // Make staging promotion fail by using a target whose parent is a regular file.
        val blocker = File(root, "not-a-dir").apply { writeText("block") }
        val impossibleTarget = File(blocker, "Maps")
        File(staging, "new.dll").writeText("new")

        assertFails { Installer.replaceMod(staging, target = impossibleTarget, installed = mod, addons = listOf(addon)) }
        assertEquals(mapOf("old.dll" to "old", "addons/Korea/map.bin" to "map"), mod.tree())
    }

    @Test
    fun `a failed update restores the old version`() {
        val mod = File(root, "plugins/Maps")
        File(mod, "old.dll").apply { parentFile.mkdirs() }.writeText("old")
        staging.deleteRecursively()

        assertFails { Installer.replaceMod(staging, target = mod, installed = mod) }
        assertEquals(mapOf("old.dll" to "old"), mod.tree())
    }

    @Test
    fun `a locked mod is left untouched`() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        val mod = File(root, "plugins/Maps")
        val dll = File(mod, "old.dll").apply { parentFile.mkdirs(); writeText("old") }
        File(mod, "extra.txt").writeText("keep")
        File(staging, "new.dll").writeText("new")

        RandomAccessFile(dll, "r").use {
            assertFails { Installer.replaceMod(staging, target = mod, installed = mod) }
            assertFalse(mod.moveTo(File(root, "moved/Maps")))
        }
        assertEquals(mapOf("old.dll" to "old", "extra.txt" to "keep"), mod.tree())
    }

    @Test
    fun `a successful dependency allows the dependent install to commit`() = withZipServer(
        zipBytes("ModA.dll" to "payload")
    ) { url ->
        val game = File(root, "game-dep-ok").apply { mkdirs() }
        val dep = CompletableDeferred(true)
        var stagedTree: Map<String, String>? = null

        val result = runBlocking {
            Installer.install(
                modId = "DepOkMod",
                url = url,
                hash = null,
                gameFolder = game,
                dependencies = listOf(dep),
                commit = { staging -> stagedTree = staging.tree() },
            ).await()
        }

        assertTrue(result)
        assertEquals(mapOf("ModA.dll" to "payload"), stagedTree)
    }

    @Test
    fun `a failed dependency aborts the dependent install without committing`() = withZipServer(
        zipBytes("ModB.dll" to "payload")
    ) { url ->
        val game = File(root, "game-dep-fail").apply { mkdirs() }
        val failedDep = CompletableDeferred(false)
        var committed = false
        var reportedError: Throwable? = null

        val result = runBlocking {
            Installer.install(
                modId = "DepFailMod",
                url = url,
                hash = null,
                gameFolder = game,
                dependencies = listOf(failedDep),
                onError = { reportedError = it },
                commit = { committed = true },
            ).await()
        }

        assertFalse(result)
        assertFalse(committed)
        assertContains(reportedError?.message.orEmpty(), "dependency")
    }

    @Test
    fun `a cancelled dependency cancels the dependent install silently`() = withZipServer(
        zipBytes("ModC.dll" to "payload")
    ) { url ->
        val game = File(root, "game-dep-cancel").apply { mkdirs() }
        val cancelledDep = CompletableDeferred<Boolean>().apply { cancel() }
        var committed = false
        var reportedError: Throwable? = null

        val job = Installer.install(
            modId = "DepCancelMod",
            url = url,
            hash = null,
            gameFolder = game,
            dependencies = listOf(cancelledDep),
            onError = { reportedError = it },
            commit = { committed = true },
        )
        runBlocking { job.join() }

        assertTrue(job.isCancelled)
        assertFalse(committed)
        assertNull(reportedError)
    }

    @Test
    fun `an update stays in place unless the parent changes`() {
        val folder = File(root, "plugins/Korea").apply { mkdirs() }
        fun meta(parent: String?, file: File? = null) = ModMeta(
            id = "Korea",
            artifact = Artifact(version = Version(1), extends = parent?.let { PackageReference(it) }),
            file = file,
        )

        assertEquals(folder, updateTarget(meta("Maps", folder), meta("Maps")))
        assertNull(updateTarget(meta("Maps", folder), meta("OtherMaps")))
        assertNull(updateTarget(null, meta("Maps")))
    }
}
