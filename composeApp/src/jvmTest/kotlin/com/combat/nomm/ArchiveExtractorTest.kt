package com.combat.nomm

import kotlinx.coroutines.runBlocking
import net.sf.sevenzipjbinding.*
import net.sf.sevenzipjbinding.impl.OutItemFactory
import net.sf.sevenzipjbinding.impl.RandomAccessFileOutStream
import net.sf.sevenzipjbinding.util.ByteArrayStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.*

class ArchiveExtractorTest {
    private val root = Files.createTempDirectory("nomm-install-test-").toFile()
    private val staging = File(root, "staging").apply { mkdirs() }

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun zip(vararg entries: Pair<String, ByteArray>) = File(root, "mod.zip").apply {
        ZipOutputStream(outputStream()).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private fun File.tree() = walkTopDown().filter { it.isFile }
        .associate { it.relativeTo(this).invariantSeparatorsPath to it.readText() }

    @Test
    fun `extracts a zip with nested folders`() = runBlocking {
        val source = zip("a.txt" to "a".toByteArray(), "dir/" to ByteArray(0), "dir/b.txt" to "b".toByteArray())
        extractArchive(source, "mod.zip", staging)
        assertEquals(mapOf("a.txt" to "a", "dir/b.txt" to "b"), staging.tree())
    }

    @Test
    fun `extracts a solid 7z`() = runBlocking {
        val files = (0 until 50).map { "f$it.bin" to Random(it).nextBytes(10_000) }
        val source = File(root, "mod.7z")
        RandomAccessFile(source, "rw").use { out ->
            SevenZip.openOutArchive7z().use { archive ->
                archive.setSolid(true)
                archive.createArchive(
                    RandomAccessFileOutStream(out), files.size,
                    object : IOutCreateCallback<IOutItem7z> {
                        override fun setTotal(total: Long) = Unit
                        override fun setCompleted(complete: Long) = Unit
                        override fun setOperationResult(ok: Boolean) = Unit
                        override fun getItemInformation(index: Int, factory: OutItemFactory<IOutItem7z>) =
                            factory.createOutItem().apply {
                                propertyPath = files[index].first
                                dataSize = files[index].second.size.toLong()
                            }

                        override fun getStream(index: Int) = ByteArrayStream(files[index].second, true)
                    })
            }
        }

        extractArchive(source, "mod.7z", staging)
        assertEquals(files.size, staging.list()?.size)
        files.forEach { (name, bytes) -> assertContentEquals(bytes, File(staging, name).readBytes()) }
    }

    @Test
    fun `copies a file that is not an archive`() = runBlocking {
        val source = File(root, "x.part").apply { writeText("just a plugin") }
        extractArchive(source, "Plugin.dll", staging)
        assertEquals(mapOf("Plugin.dll" to "just a plugin"), staging.tree())
    }

    @Test
    fun `rejects unsafe paths before writing anything`() {
        val source = zip("good/" to ByteArray(0), "good/a.txt" to "x".toByteArray(), "../evil.txt" to "x".toByteArray())
        assertFailsWith<SecurityException> { runBlocking { extractArchive(source, "mod.zip", staging) } }
        assertEquals(emptyList(), staging.list()?.toList())
    }

    @Test
    fun `fallbackFileName strips query and fragment, decodes spaces, and guards empty names`() {
        assertEquals("My Mod.dll", fallbackFileName("https://example.com/mods/My%20Mod.dll?token=1#top", "MyMod"))
        assertEquals("MyMod.bin", fallbackFileName("https://example.com/download/", "MyMod"))
        assertEquals("NOSMR.dll", fallbackFileName("https://github.com/x/y/NOSMR.dll?raw=1", "NOSMR"))
    }

    @Test
    fun `reports an empty archive`() {
        assertFailsWith<IOException> { runBlocking { extractArchive(zip("dir/" to ByteArray(0)), "mod.zip", staging) } }
    }

    @Test
    fun `reports a damaged archive`() {
        val source = zip("data.bin" to Random(3).nextBytes(100_000))
        RandomAccessFile(source, "rw").use { it.seek(50_000); it.write(ByteArray(1000)) }
        assertFails { runBlocking { extractArchive(source, "mod.zip", staging) } }
    }
}
