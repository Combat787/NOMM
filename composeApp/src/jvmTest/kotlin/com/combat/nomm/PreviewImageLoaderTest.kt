package com.combat.nomm

import coil3.PlatformContext
import coil3.decode.DataSource
import coil3.disk.DiskCache
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.toByteString
import okio.Path.Companion.toOkioPath
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class PreviewImageLoaderTest {
    private val imageBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
    private val imageHash = imageBytes.toByteString().sha256().hex()
    private val cacheDir = Files.createTempDirectory("nomm-preview-cache-").toFile()
    private val diskCache = DiskCache.Builder()
        .directory(cacheDir.toOkioPath())
        .maxSizeBytes(10L * 1024 * 1024)
        .build()
    private val client = HttpClient(OkHttp)
    private val requestCount = AtomicInteger(0)
    private var handler: (HttpExchange) -> Unit = { exchange ->
        exchange.responseHeaders.add("Content-Type", "image/png")
        exchange.sendResponseHeaders(200, imageBytes.size.toLong())
        exchange.responseBody.use { it.write(imageBytes) }
    }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/preview.png") { exchange ->
            requestCount.incrementAndGet()
            handler(exchange)
        }
        start()
    }

    @AfterTest
    fun cleanUp() {
        server.stop(0)
        client.close()
        diskCache.shutdown()
        cacheDir.deleteRecursively()
    }

    private fun extension(hash: String? = imageHash) = Extension(
        id = "TestMod",
        artifacts = emptyList(),
        imageUrl = "http://127.0.0.1:${server.address.port}/preview.png",
        imageHash = hash,
    )

    @Test
    fun `caches validated preview image on disk and serves subsequent fetches from disk`() = runBlocking {
        val ext = extension()
        val options = Options(PlatformContext.INSTANCE)

        val first = HashValidatingFetcher(ext, options, client, diskCache).fetch() as SourceFetchResult
        assertEquals(DataSource.NETWORK, first.dataSource)
        assertEquals("image/png", first.mimeType)
        assertContentEquals(imageBytes, first.source.source().readByteArray())
        first.source.close()
        assertEquals(1, requestCount.get())

        val second = HashValidatingFetcher(ext, options, client, diskCache).fetch() as SourceFetchResult
        assertEquals(DataSource.DISK, second.dataSource)
        assertEquals("image/png", second.mimeType)
        assertContentEquals(imageBytes, second.source.source().readByteArray())
        second.source.close()
        assertEquals(1, requestCount.get())
    }

    @Test
    fun `refetches when imageHash changes in manifest`() = runBlocking {
        val options = Options(PlatformContext.INSTANCE)
        val first = HashValidatingFetcher(extension(imageHash), options, client, diskCache).fetch() as SourceFetchResult
        first.source.close()

        val updatedBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 9, 8, 7, 6)
        val updatedHash = updatedBytes.toByteString().sha256().hex()
        handler = { exchange ->
            exchange.responseHeaders.add("Content-Type", "image/png")
            exchange.sendResponseHeaders(200, updatedBytes.size.toLong())
            exchange.responseBody.use { it.write(updatedBytes) }
        }

        val second = HashValidatingFetcher(extension(updatedHash), options, client, diskCache).fetch() as SourceFetchResult
        assertEquals(DataSource.NETWORK, second.dataSource)
        assertContentEquals(updatedBytes, second.source.source().readByteArray())
        second.source.close()
        assertEquals(2, requestCount.get())
    }

    @Test
    fun `does not cache image on hash mismatch`() = runBlocking {
        val options = Options(PlatformContext.INSTANCE)
        val badExt = extension("0".repeat(64))

        assertFailsWith<IllegalStateException> {
            HashValidatingFetcher(badExt, options, client, diskCache).fetch()
        }
        assertNull(diskCache.openSnapshot(previewImageCacheKey(badExt)))
    }

    @Test
    fun `does not cache HTTP error responses`() = runBlocking {
        handler = { exchange ->
            exchange.sendResponseHeaders(404, 9)
            exchange.responseBody.use { it.write("Not Found".toByteArray()) }
        }
        val options = Options(PlatformContext.INSTANCE)
        val ext = extension(hash = null)

        assertFailsWith<IOException> {
            HashValidatingFetcher(ext, options, client, diskCache).fetch()
        }
        assertNull(diskCache.openSnapshot(previewImageCacheKey(ext)))
    }
}
