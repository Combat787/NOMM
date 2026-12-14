package com.combat.nomm

import androidx.compose.runtime.Composable
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.LocalPlatformContext
import coil3.compose.setSingletonImageLoaderFactory
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.filesDir
import io.github.vinceglb.filekit.path
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import okio.Buffer
import okio.ByteString.Companion.toByteString
import okio.Path.Companion.toPath
import java.io.IOException

internal fun previewImageCacheKey(data: Extension): String {
    val hashOrUrl = data.imageHash?.takeIf { it.isNotBlank() } ?: data.imageUrl ?: "no_image"
    return "${data.id}_$hashOrUrl"
}

class PreviewImageKeyer : Keyer<Extension> {
    override fun key(data: Extension, options: Options): String = previewImageCacheKey(data)
}

@OptIn(ExperimentalCoilApi::class)
class HashValidatingFetcher(
    private val data: Extension,
    private val options: Options,
    private val ktorClient: HttpClient,
    private val diskCache: DiskCache? = null,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val url = data.imageUrl ?: throw IllegalArgumentException("Image URL is null for ID ${data.id}")
        val cacheKey = options.diskCacheKey ?: previewImageCacheKey(data)

        val cache = diskCache
        if (cache != null && options.diskCachePolicy.readEnabled) {
            val snapshot = cache.openSnapshot(cacheKey)
            if (snapshot != null) {
                val cachedMimeType = runCatching {
                    if (cache.fileSystem.exists(snapshot.metadata)) {
                        cache.fileSystem.read(snapshot.metadata) { readUtf8() }.ifBlank { null }
                    } else null
                }.getOrNull()
                return SourceFetchResult(
                    source = ImageSource(
                        file = snapshot.data,
                        fileSystem = cache.fileSystem,
                        diskCacheKey = cacheKey,
                        closeable = snapshot,
                    ),
                    mimeType = cachedMimeType,
                    dataSource = DataSource.DISK,
                )
            }
        }

        val response = ktorClient.get(url)
        if (!response.status.isSuccess()) {
            throw IOException("Failed to fetch preview image for ID ${data.id}: HTTP ${response.status.value}")
        }
        val bytes = response.bodyAsBytes()

        val expectedHash = data.imageHash
        if (!expectedHash.isNullOrBlank()) {
            val downloadedHash = bytes.toByteString().sha256().hex()
            if (!downloadedHash.equals(expectedHash, ignoreCase = true)) {
                throw IllegalStateException(
                    "Image hash mismatch for ID ${data.id}! Expected: $expectedHash, Downloaded: $downloadedHash"
                )
            }
        }

        val mimeType = response.contentType()?.toString()

        if (diskCache != null && options.diskCachePolicy.writeEnabled) {
            val editor = diskCache.openEditor(cacheKey)
            if (editor != null) {
                val committed = try {
                    diskCache.fileSystem.write(editor.data) { write(bytes) }
                    if (mimeType != null) {
                        diskCache.fileSystem.write(editor.metadata) { writeUtf8(mimeType) }
                    }
                    editor.commitAndOpenSnapshot()
                } catch (e: Throwable) {
                    runCatching { editor.abort() }
                    throw e
                }
                if (committed != null) {
                    return SourceFetchResult(
                        source = ImageSource(
                            file = committed.data,
                            fileSystem = diskCache.fileSystem,
                            diskCacheKey = cacheKey,
                            closeable = committed,
                        ),
                        mimeType = mimeType,
                        dataSource = DataSource.NETWORK,
                    )
                }
            }
        }

        return SourceFetchResult(
            source = ImageSource(
                source = Buffer().write(bytes),
                fileSystem = options.fileSystem
            ),
            mimeType = mimeType,
            dataSource = DataSource.NETWORK
        )
    }

    class Factory(private val ktorClient: HttpClient) : Fetcher.Factory<Extension> {
        override fun create(data: Extension, options: Options, imageLoader: ImageLoader): Fetcher? {
            if (data.imageUrl.isNullOrBlank()) return null
            return HashValidatingFetcher(data, options, ktorClient, imageLoader.diskCache)
        }
    }
}

@Composable
fun SetupCoil(ktorClient: HttpClient) {
    val platformContext = LocalPlatformContext.current

    setSingletonImageLoaderFactory {
        val previewImagesPath = "${FileKit.filesDir.path}/previewImages".toPath()

        ImageLoader.Builder(platformContext)
            .diskCache {
                DiskCache.Builder()
                    .directory(previewImagesPath)
                    .maxSizeBytes(100L * 1024 * 1024)
                    .build()
            }
            .components {
                add(PreviewImageKeyer())
                add(HashValidatingFetcher.Factory(ktorClient))
            }
            .build()
    }
}