package com.combat.nomm

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

class DownloaderTest {
    private val content = Random(1).nextBytes(3_000_000)
    private val sha256 = MessageDigest.getInstance("SHA-256").digest(content)
    private val dir = Files.createTempDirectory("nomm-download-test-").toFile()
    private val file = File(dir, "mod.part")
    private val client = HttpClient(OkHttp) { install(HttpTimeout) { requestTimeoutMillis = 300 } }

    private val executor = Executors.newCachedThreadPool()
    private val ranges = mutableListOf<String?>()
    private var handler: (HttpExchange) -> Unit = {}
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = this@DownloaderTest.executor
        createContext("/") { exchange ->
            ranges += exchange.requestHeaders.getFirst("Range")
            exchange.use(handler)
        }
        start()
    }

    @AfterTest
    fun cleanUp() {
        server.stop(0)
        executor.shutdownNow()
        client.close()
        dir.deleteRecursively()
    }

    private fun download(hash: ByteArray? = sha256, attempts: Int = 3, onProgress: (DownloadProgress) -> Unit = {}) =
        runBlocking {
            val url = "http://127.0.0.1:${server.address.port}/mod.zip"
            downloadToFile(client, url, file, hash, attempts, 1.milliseconds, onProgress)
        }

    /** Serves [content] like GitHub does, but closes the connection after [limit] bytes. */
    private fun HttpExchange.serve(etag: String? = "\"v1\"", limit: Int = Int.MAX_VALUE, body: ByteArray = content) {
        val offset = requestHeaders.getFirst("Range")
            ?.takeIf { requestHeaders.getFirst("If-Range") == etag }
            ?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
        etag?.let { responseHeaders.add("ETag", it) }
        if (offset != null) responseHeaders.add("Content-Range", "bytes $offset-${body.size - 1}/${body.size}")
        val start = offset ?: 0
        sendResponseHeaders(if (offset != null) 206 else 200, (body.size - start).toLong())
        responseBody.write(body, start, minOf(limit, body.size - start))
        responseBody.flush()
        // Closing early resets the connection, which would discard bytes the client has not read yet.
        if (limit < body.size - start) Thread.sleep(100)
    }

    @Test
    fun `downloads the file and reports the final size`() {
        handler = { it.serve() }
        var last: DownloadProgress? = null
        download { last = it }

        assertContentEquals(content, file.readBytes())
        assertEquals(content.size.toLong(), last?.downloaded)
        assertEquals(content.size.toLong(), last?.total)
        assertFalse(etagFileOf(file).exists())
    }

    @Test
    fun `resumes after every disconnect while there is progress`() {
        // Takes at least six requests, which is more than the number of attempts without progress.
        handler = { it.serve(limit = 500_000) }
        download()

        assertContentEquals(content, file.readBytes())
        assertTrue(ranges.size >= 6)
        val offsets = ranges.map { it?.removePrefix("bytes=")?.removeSuffix("-")?.toLong() ?: 0L }
        assertEquals(offsets.sorted(), offsets)
    }

    @Test
    fun `resumes a partial file from an earlier call`() {
        handler = { it.serve(limit = 1_000_000) }
        assertFails { download(attempts = 1) }
        val partial = file.length()
        assertTrue(partial > 0)

        handler = { it.serve() }
        download()
        assertEquals("bytes=$partial-", ranges.last())
        assertContentEquals(content, file.readBytes())
    }

    @Test
    fun `starts over when the file changed on the server`() {
        handler = { it.serve(etag = "\"old\"", limit = 1_000_000, body = Random(2).nextBytes(2_000_000)) }
        assertFails { download(attempts = 1) }

        handler = { it.serve(etag = "\"new\"") }
        download()
        assertContentEquals(content, file.readBytes())
    }

    @Test
    fun `starts over when the server has no etag`() {
        handler = { it.serve(etag = null, limit = if (ranges.size == 1) 1_000_000 else Int.MAX_VALUE) }
        download()
        assertEquals(listOf<String?>(null, null), ranges)
        assertContentEquals(content, file.readBytes())
    }

    @Test
    fun `gives up when there is no progress`() {
        handler = { it.sendResponseHeaders(503, -1) }
        assertFails { download() }
        assertEquals(3, ranges.size)
    }

    @Test
    fun `a missing file fails at once and leaves nothing behind`() {
        handler = {
            it.sendResponseHeaders(404, 9)
            it.responseBody.write("Not Found".toByteArray())
        }
        assertFails { download(hash = null) }
        assertEquals(1, ranges.size)
        assertFalse(file.exists())
    }

    @Test
    fun `a file larger than the free disk space is not started`() {
        handler = {
            it.responseHeaders.add("ETag", "\"huge\"")
            it.sendResponseHeaders(200, Long.MAX_VALUE / 2)
            it.responseBody.write(0)
            it.responseBody.flush()
            Thread.sleep(100)
        }
        assertContains(assertFails { download() }.message.orEmpty(), "disk space")
        assertEquals(1, ranges.size)
        assertFalse(file.exists())
        assertFalse(etagFileOf(file).exists())
    }

    @Test
    fun `restarts progress tracking when the server file changes mid-download`() {
        val oldBody = Random(9).nextBytes(2_500_000)
        var calls = 0
        handler = { exchange ->
            calls++
            if (calls == 1) {
                exchange.serve(etag = "\"old\"", limit = 2_000_000, body = oldBody)
            } else {
                // Every chunk below the old 2 MB offset must still count as progress on the new ETag.
                exchange.serve(etag = "\"new\"", limit = 400_000, body = content)
            }
        }
        download()
        assertContentEquals(content, file.readBytes())
    }

    @Test
    fun `retries cleanly after a corrupt partial file even after earlier stalls`() {
        file.writeBytes(ByteArray(1000))
        etagFileOf(file).writeText("\"v1\"")
        var calls = 0
        handler = { exchange ->
            calls++
            when {
                calls <= 2 -> exchange.sendResponseHeaders(503, -1)
                else -> exchange.serve()
            }
        }
        download(attempts = 3)
        assertContentEquals(content, file.readBytes())
        assertEquals(4, calls)
    }

    @Test
    fun `transient 503 preserves the partial file and resumes on the next attempt`() {
        var calls = 0
        handler = { exchange ->
            calls++
            when (calls) {
                1 -> exchange.serve(limit = 1_000_000)
                2 -> exchange.sendResponseHeaders(503, -1)
                else -> exchange.serve()
            }
        }
        download()
        assertContentEquals(content, file.readBytes())
        assertEquals(3, calls)
        assertTrue(ranges[2]?.startsWith("bytes=") == true)
    }

    @Test
    fun `ignores an empty etag file`() {
        file.writeBytes(ByteArray(1000))
        etagFileOf(file).writeText("")
        handler = { it.serve() }
        download()
        assertEquals(listOf<String?>(null), ranges)
        assertContentEquals(content, file.readBytes())
    }

    @Test
    fun `cleanUpWorkDir keeps an old etag for a recently resumed partial file and prunes orphans`() {
        val game = File(dir, "game").apply { mkdirs() }
        val work = File(game, ".nomm").apply { mkdirs() }
        val tenDaysAgo = System.currentTimeMillis() - 10L * 24 * 60 * 60 * 1000

        val resumedPart = File(work, "resumed.part").apply { writeText("partial") }
        val resumedEtag = etagFileOf(resumedPart).apply {
            writeText("\"v1\"")
            setLastModified(tenDaysAgo)
        }
        val expiredPart = File(work, "expired.part").apply {
            writeText("old")
            setLastModified(tenDaysAgo)
        }
        val expiredEtag = etagFileOf(expiredPart).apply { writeText("\"old\"") }
        val orphanEtag = File(work, "orphan.part.etag").apply { writeText("\"ghost\"") }
        val staging = File(work, "staging-leftover").apply { mkdirs(); File(this, "a.txt").writeText("x") }

        Installer.cleanUpWorkDir(game)

        assertTrue(resumedPart.exists())
        assertTrue(resumedEtag.exists())
        assertFalse(expiredPart.exists())
        assertFalse(expiredEtag.exists())
        assertFalse(orphanEtag.exists())
        assertFalse(staging.exists())
    }

    @Test
    fun `a clean download with the wrong hash is not repeated`() {
        handler = { it.serve() }
        assertFails { download(hash = ByteArray(32)) }
        assertEquals(1, ranges.size)
        assertFalse(file.exists())
    }

    @Test
    fun `a corrupt partial file is downloaded again`() {
        file.writeBytes(ByteArray(1000))
        etagFileOf(file).writeText("\"v1\"")
        handler = { it.serve() }
        download()
        assertEquals(listOf("bytes=1000-", null), ranges)
        assertContentEquals(content, file.readBytes())
    }

    @Test
    fun `a slow download outlives the request timeout`() {
        handler = {
            it.sendResponseHeaders(200, content.size.toLong())
            content.asList().chunked(1_000_000).forEach { chunk ->
                it.responseBody.write(chunk.toByteArray())
                it.responseBody.flush()
                Thread.sleep(200)
            }
        }
        download(attempts = 1)
        assertContentEquals(content, file.readBytes())
    }

    @Test
    fun `parses manifest hashes`() {
        val hex = sha256.toHexString()
        assertContentEquals(sha256, parseSha256("sha256:$hex"))
        assertContentEquals(sha256, parseSha256(hex.uppercase()))
        assertNull(parseSha256(null))
        assertNull(parseSha256(""))
        assertFailsWith<IllegalArgumentException> { parseSha256("sha256:PASTE_RELEASE_ZIP_SHA256_HERE") }
    }
}
