package com.combat.nomm

import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.filesDir
import io.ktor.client.plugins.timeout
import io.ktor.client.request.head
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal const val NEGATIVE_CACHE_TTL_MILLIS = 24L * 60L * 60L * 1000L
private const val PROGRESS_EMIT_INTERVAL_MILLIS = 250L
private const val DISK_SAVE_INTERVAL_MILLIS = 3_000L
private const val DEFAULT_RETRY_AFTER_MILLIS = 5_000L
private const val MIN_RETRY_AFTER_MILLIS = 1_000L
private const val MAX_RETRY_AFTER_MILLIS = 30_000L

private val MOD_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd")
private val MOD_DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

data class ModDateInfo(
    val uploadedAt: Instant? = null,
    val updatedAt: Instant? = null,
    val resolved: Boolean = false,
)

@Serializable
data class CachedUrlDate(
    val epochMillis: Long? = null,
    val checkedAtMillis: Long,
)

@Serializable
data class ModDatesDiskCache(
    val entries: Map<String, CachedUrlDate> = emptyMap(),
)

sealed interface HeadDateResult {
    data class Found(val instant: Instant) : HeadDateResult
    data object Unavailable : HeadDateResult
    data class RateLimited(val retryAfterMillis: Long) : HeadDateResult
    data object TransientError : HeadDateResult
}

private fun String?.toHttpUrlOrNull(): String? {
    val trimmed = this?.trim() ?: return null
    if (trimmed.isEmpty()) return null
    return if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
        trimmed
    } else {
        null
    }
}

fun parseIsoTimestamp(raw: String?): Instant? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { OffsetDateTime.parse(trimmed).toInstant() }
        .recoverCatching { Instant.parse(trimmed) }
        .getOrNull()
}

fun parseHttpDate(headerValue: String?): Instant? {
    val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }
        .getOrNull()
        ?: parseIsoTimestamp(trimmed)
}

fun formatModDate(instant: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
    MOD_DATE_FORMATTER.withZone(zone).format(instant)

fun formatModDateTime(instant: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
    MOD_DATE_TIME_FORMATTER.withZone(zone).format(instant)

fun targetDateUrlsFor(ext: Extension): Pair<String?, String?> {
    val httpArtifacts = ext.artifacts.filter { it.resolvedDownloadUrl.toHttpUrlOrNull() != null }
    if (httpArtifacts.isEmpty()) return null to null
    val oldest = httpArtifacts.minByOrNull { it.version }?.resolvedDownloadUrl?.toHttpUrlOrNull()
    val latest = httpArtifacts.maxByOrNull { it.version }?.resolvedDownloadUrl?.toHttpUrlOrNull()
    return oldest to latest
}

internal fun adjacentFallbackUrlsFor(ext: Extension): Pair<String?, String?> {
    val sorted = ext.artifacts
        .filter { it.resolvedDownloadUrl.toHttpUrlOrNull() != null }
        .sortedBy { it.version }
    if (sorted.size <= 2) return null to null
    val secondOldest = sorted[1].resolvedDownloadUrl?.toHttpUrlOrNull()
    val secondNewest = sorted[sorted.lastIndex - 1].resolvedDownloadUrl?.toHttpUrlOrNull()
    return secondOldest to secondNewest
}

fun isCacheEntryFresh(entry: CachedUrlDate, nowMillis: Long): Boolean =
    entry.epochMillis != null || (nowMillis - entry.checkedAtMillis) < NEGATIVE_CACHE_TTL_MILLIS

private fun manifestDateInfoOrNull(ext: Extension): ModDateInfo? {
    val artifactInstants = ext.artifacts.mapNotNull { parseIsoTimestamp(it.publishedAt) }
    val minCandidate = listOfNotNull(parseIsoTimestamp(ext.uploadedAt), artifactInstants.minOrNull()).minOrNull()
    val maxCandidate = listOfNotNull(parseIsoTimestamp(ext.updatedAt), artifactInstants.maxOrNull()).maxOrNull()
    if (minCandidate == null && maxCandidate == null) return null

    return if (minCandidate != null && maxCandidate != null) {
        ModDateInfo(
            uploadedAt = minOf(minCandidate, maxCandidate),
            updatedAt = maxOf(minCandidate, maxCandidate),
            resolved = true,
        )
    } else {
        ModDateInfo(
            uploadedAt = minCandidate,
            updatedAt = maxCandidate,
            resolved = true,
        )
    }
}

fun resolveModDateInfo(
    ext: Extension,
    urlCache: Map<String, CachedUrlDate>,
    nowMillis: Long,
): ModDateInfo {
    manifestDateInfoOrNull(ext)?.let { return it }

    val instants = ext.artifacts.mapNotNull { artifact ->
        artifact.resolvedDownloadUrl?.toHttpUrlOrNull()?.let { url ->
            urlCache[url]?.epochMillis?.let(Instant::ofEpochMilli)
        }
    }
    val (oldestUrl, latestUrl) = targetDateUrlsFor(ext)
    val targetUrls = listOfNotNull(oldestUrl, latestUrl).distinct()
    val resolved = targetUrls.isEmpty() || targetUrls.all { url ->
        urlCache[url]?.let { isCacheEntryFresh(it, nowMillis) } == true
    }

    return ModDateInfo(
        uploadedAt = instants.minOrNull(),
        updatedAt = instants.maxOrNull(),
        resolved = resolved,
    )
}

fun resolveArtifactPublishedAt(
    artifact: Artifact,
    urlCache: Map<String, CachedUrlDate>,
): Instant? =
    parseIsoTimestamp(artifact.publishedAt)
        ?: artifact.resolvedDownloadUrl?.toHttpUrlOrNull()?.let { url ->
            urlCache[url]?.epochMillis?.let(Instant::ofEpochMilli)
        }

internal suspend fun fetchUrlLastModified(url: String): HeadDateResult {
    return try {
        val response = NetworkClient.client.head(url) {
            timeout {
                requestTimeoutMillis = 15_000
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 10_000
            }
        }
        when {
            response.status == HttpStatusCode.TooManyRequests || response.status == HttpStatusCode.ServiceUnavailable -> {
                val retryAfterSeconds = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
                val retryAfterMillis = if (retryAfterSeconds != null) {
                    (retryAfterSeconds * 1000L).coerceIn(MIN_RETRY_AFTER_MILLIS, MAX_RETRY_AFTER_MILLIS)
                } else {
                    DEFAULT_RETRY_AFTER_MILLIS
                }
                HeadDateResult.RateLimited(retryAfterMillis)
            }

            response.status.isSuccess() -> {
                val parsed = parseHttpDate(response.headers[HttpHeaders.LastModified])
                if (parsed != null) HeadDateResult.Found(parsed) else HeadDateResult.Unavailable
            }

            response.status == HttpStatusCode.NotFound || response.status == HttpStatusCode.Gone -> {
                HeadDateResult.Unavailable
            }

            else -> HeadDateResult.TransientError
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.log("Failed to fetch Last-Modified for $url: ${e.message}")
        HeadDateResult.TransientError
    }
}

internal class ModDatesSyncEngine(
    private val fetcher: suspend (String) -> HeadDateResult,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val concurrency: Int = 6,
    private val maxRetries: Int = 2,
) {
    private val rateLimitUntilEpochMs = AtomicLong(0L)

    fun buildAllModDates(
        mods: Collection<Extension>,
        urlCache: Map<String, CachedUrlDate>,
        now: Long = nowMillis(),
    ): Map<String, ModDateInfo> {
        val result = HashMap<String, ModDateInfo>(mods.size)
        for (ext in mods) {
            result[ext.id] = resolveModDateInfo(ext, urlCache, now)
        }
        return result
    }

    suspend fun sync(
        mods: Collection<Extension>,
        initialCache: Map<String, CachedUrlDate>,
        retryFailed: Boolean = false,
        onProgress: suspend (
            urlCache: Map<String, CachedUrlDate>,
            modDates: Map<String, ModDateInfo>,
            completed: Int,
            total: Int,
        ) -> Unit,
    ): Map<String, CachedUrlDate> {
        val cache = ConcurrentHashMap<String, CachedUrlDate>(initialCache)
        val now = nowMillis()

        val realMods = mods
            .filter { it.real && manifestDateInfoOrNull(it) == null }
            .sortedByDescending { it.downloadCount ?: -1 }

        val fallbacksByPrimaryUrl = HashMap<String, MutableList<String>>()
        val queuedSet = LinkedHashSet<String>()

        fun needsFetch(url: String): Boolean {
            val existing = cache[url] ?: return true
            if (existing.epochMillis != null) return false
            return retryFailed || !isCacheEntryFresh(existing, now)
        }

        for (ext in realMods) {
            val (oldestUrl, latestUrl) = targetDateUrlsFor(ext)
            val (secondOldestUrl, secondNewestUrl) = adjacentFallbackUrlsFor(ext)

            if (oldestUrl != null && needsFetch(oldestUrl)) {
                queuedSet.add(oldestUrl)
                if (secondOldestUrl != null && secondOldestUrl != oldestUrl && secondOldestUrl != latestUrl) {
                    fallbacksByPrimaryUrl.getOrPut(oldestUrl) { mutableListOf() }.add(secondOldestUrl)
                }
            }
            if (latestUrl != null && needsFetch(latestUrl)) {
                queuedSet.add(latestUrl)
                if (secondNewestUrl != null && secondNewestUrl != latestUrl && secondNewestUrl != oldestUrl) {
                    fallbacksByPrimaryUrl.getOrPut(latestUrl) { mutableListOf() }.add(secondNewestUrl)
                }
            }
        }

        val urlsToFetch = queuedSet.toList()
        if (urlsToFetch.isEmpty()) {
            val snapshot = cache.toMap()
            onProgress(snapshot, buildAllModDates(mods, snapshot, nowMillis()), 0, 0)
            return snapshot
        }

        val total = urlsToFetch.size
        val completed = AtomicInteger(0)
        val claimedFallbacks = ConcurrentHashMap.newKeySet<String>()
        val emitMutex = Mutex()
        val lastEmitMs = AtomicLong(0L)
        val semaphore = Semaphore(concurrency)

        suspend fun maybeEmit(force: Boolean = false) {
            emitMutex.withLock {
                val currentMs = nowMillis()
                val done = completed.get()
                val elapsed = currentMs - lastEmitMs.get()
                if (force || done <= concurrency || elapsed >= PROGRESS_EMIT_INTERVAL_MILLIS) {
                    lastEmitMs.set(currentMs)
                    val snapshot = cache.toMap()
                    onProgress(snapshot, buildAllModDates(mods, snapshot, currentMs), done, total)
                }
            }
        }

        coroutineScope {
            urlsToFetch.forEach { url ->
                launch {
                    semaphore.withPermit {
                        val entry = fetchWithRetry(url)
                        if (entry != null) {
                            cache[url] = entry
                            if (entry.epochMillis == null) {
                                val fallbackUrls = fallbacksByPrimaryUrl[url].orEmpty()
                                for (fallbackUrl in fallbackUrls) {
                                    if (fallbackUrl in queuedSet) continue
                                    if (!needsFetch(fallbackUrl)) continue
                                    if (!claimedFallbacks.add(fallbackUrl)) continue
                                    val fallbackEntry = fetchWithRetry(fallbackUrl)
                                    if (fallbackEntry != null) {
                                        cache[fallbackUrl] = fallbackEntry
                                    }
                                    break
                                }
                            }
                        }
                        completed.incrementAndGet()
                        maybeEmit()
                    }
                }
            }
        }

        maybeEmit(force = true)
        return cache.toMap()
    }

    suspend fun fetchUrls(
        urls: Collection<String>,
        initialCache: Map<String, CachedUrlDate>,
        retryFailed: Boolean = false,
    ): Map<String, CachedUrlDate> {
        val cache = ConcurrentHashMap<String, CachedUrlDate>(initialCache)
        val now = nowMillis()
        val toFetch = urls.mapNotNull { it.toHttpUrlOrNull() }.distinct().filter { url ->
            val existing = cache[url] ?: return@filter true
            if (existing.epochMillis != null) return@filter false
            retryFailed || !isCacheEntryFresh(existing, now)
        }
        if (toFetch.isEmpty()) return cache.toMap()

        val semaphore = Semaphore(minOf(concurrency, 4))
        coroutineScope {
            toFetch.forEach { url ->
                launch {
                    semaphore.withPermit {
                        val entry = fetchWithRetry(url)
                        if (entry != null) {
                            cache[url] = entry
                        }
                    }
                }
            }
        }
        return cache.toMap()
    }

    private suspend fun fetchWithRetry(url: String): CachedUrlDate? {
        for (attempt in 0..maxRetries) {
            val waitUntil = rateLimitUntilEpochMs.get()
            val waitMs = waitUntil - nowMillis()
            if (waitMs > 0L) {
                delayFn(waitMs)
            }

            when (val result = fetcher(url)) {
                is HeadDateResult.Found -> {
                    return CachedUrlDate(epochMillis = result.instant.toEpochMilli(), checkedAtMillis = nowMillis())
                }

                HeadDateResult.Unavailable -> {
                    return CachedUrlDate(epochMillis = null, checkedAtMillis = nowMillis())
                }

                is HeadDateResult.RateLimited -> {
                    val targetUntil = nowMillis() + result.retryAfterMillis
                    rateLimitUntilEpochMs.updateAndGet { maxOf(it, targetUntil) }
                    if (attempt == maxRetries) {
                        return null
                    }
                }

                HeadDateResult.TransientError -> {
                    if (attempt == maxRetries) {
                        return CachedUrlDate(epochMillis = null, checkedAtMillis = nowMillis())
                    }
                    delayFn(500L * (1L shl attempt))
                }
            }
        }
        return null
    }
}

object ModDatesRepository {
    private val cacheLock = Mutex()
    private val engine = ModDatesSyncEngine(fetcher = ::fetchUrlLastModified)

    @Volatile
    private var cacheLoaded = false

    @Volatile
    private var activeMods: Collection<Extension> = emptyList()

    private var syncJob: Job? = null
    private var lastDiskSaveMs = 0L

    private val _urlDates = MutableStateFlow<Map<String, CachedUrlDate>>(emptyMap())
    val urlDates: StateFlow<Map<String, CachedUrlDate>> get() = _urlDates

    private val _modDates = MutableStateFlow<Map<String, ModDateInfo>>(emptyMap())
    val modDates: StateFlow<Map<String, ModDateInfo>> get() = _modDates

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> get() = _isSyncing

    private val _syncProgress = MutableStateFlow(0 to 0)
    val syncProgress: StateFlow<Pair<Int, Int>> get() = _syncProgress

    private fun resolveCacheFile(): File? = runCatching {
        File(FileKit.filesDir.file, "mod_dates.json")
    }.getOrNull()

    private fun ensureCacheLoaded() {
        if (cacheLoaded) return
        synchronized(this) {
            if (cacheLoaded) return
            val file = resolveCacheFile()
            if (file != null && file.exists()) {
                val loaded = runCatching {
                    json.decodeFromString<ModDatesDiskCache>(file.readText())
                }.getOrNull()
                if (loaded != null) {
                    _urlDates.value = loaded.entries
                }
            }
            cacheLoaded = true
        }
    }

    fun syncForManifest(mods: Collection<Extension>, retryFailed: Boolean = false) {
        ensureCacheLoaded()
        val snapshotMods = mods.toList()
        activeMods = snapshotMods

        syncJob?.cancel()
        val currentCache = _urlDates.value
        _modDates.value = engine.buildAllModDates(snapshotMods, currentCache)

        syncJob = scope.launch(Dispatchers.IO) {
            _isSyncing.value = true
            try {
                val updatedCache = engine.sync(
                    mods = snapshotMods,
                    initialCache = _urlDates.value,
                    retryFailed = retryFailed,
                ) { urlCacheSnapshot, _, completed, total ->
                    val merged = mergeUrlCaches(_urlDates.value, urlCacheSnapshot)
                    _urlDates.value = merged
                    _modDates.value = engine.buildAllModDates(activeMods, merged)
                    _syncProgress.value = completed to total
                    val now = System.currentTimeMillis()
                    if (total > 0 && now - lastDiskSaveMs >= DISK_SAVE_INTERVAL_MILLIS) {
                        lastDiskSaveMs = now
                        saveCache()
                    }
                }
                val merged = mergeUrlCaches(_urlDates.value, updatedCache)
                _urlDates.value = merged
                _modDates.value = engine.buildAllModDates(activeMods, merged)
                saveCache()
            } catch (e: CancellationException) {
                throw e
            } finally {
                _isSyncing.value = false
            }
        }
    }

    fun prioritizeMod(mod: Extension) {
        if (!mod.real || manifestDateInfoOrNull(mod) != null) return
        ensureCacheLoaded()
        val (oldestUrl, latestUrl) = targetDateUrlsFor(mod)
        val urls = listOfNotNull(oldestUrl, latestUrl).distinct()
        if (urls.isEmpty()) return

        scope.launch(Dispatchers.IO) {
            val fetched = engine.fetchUrls(urls, _urlDates.value)
            val merged = mergeUrlCaches(_urlDates.value, fetched)
            if (merged != _urlDates.value) {
                _urlDates.value = merged
                val updatedModDates = _modDates.value.toMutableMap()
                updatedModDates[mod.id] = resolveModDateInfo(mod, merged, System.currentTimeMillis())
                _modDates.value = updatedModDates
                saveCache()
            }
        }
    }

    fun ensureAllArtifactsLoaded(mod: Extension) {
        if (!mod.real) return
        ensureCacheLoaded()
        val urls = mod.artifacts.mapNotNull { it.resolvedDownloadUrl?.toHttpUrlOrNull() }.distinct()
        if (urls.isEmpty()) return

        scope.launch(Dispatchers.IO) {
            val fetched = engine.fetchUrls(urls, _urlDates.value)
            val merged = mergeUrlCaches(_urlDates.value, fetched)
            if (merged != _urlDates.value) {
                _urlDates.value = merged
                val updatedModDates = _modDates.value.toMutableMap()
                updatedModDates[mod.id] = resolveModDateInfo(mod, merged, System.currentTimeMillis())
                _modDates.value = updatedModDates
                saveCache()
            }
        }
    }

    suspend fun saveCache() {
        ensureCacheLoaded()
        cacheLock.withLock {
            withContext(Dispatchers.IO) {
                val file = resolveCacheFile() ?: return@withContext
                runCatching {
                    file.parentFile?.mkdirs()
                    val tempFile = File(file.parentFile, "${file.name}.tmp")
                    tempFile.writeText(json.encodeToString(ModDatesDiskCache(entries = _urlDates.value)))
                    try {
                        Files.move(
                            tempFile.toPath(),
                            file.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE,
                        )
                    } catch (_: Exception) {
                        Files.move(
                            tempFile.toPath(),
                            file.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    }
                }.onFailure { e ->
                    Log.log("Failed to save mod dates cache: ${e.message}")
                }
            }
        }
    }

    private fun mergeUrlCaches(
        existing: Map<String, CachedUrlDate>,
        incoming: Map<String, CachedUrlDate>,
    ): Map<String, CachedUrlDate> {
        if (incoming.isEmpty()) return existing
        val merged = HashMap<String, CachedUrlDate>(existing.size + incoming.size)
        merged.putAll(existing)
        for ((url, entry) in incoming) {
            val prev = merged[url]
            if (prev == null) {
                merged[url] = entry
            } else if (prev.epochMillis == null && entry.epochMillis != null) {
                merged[url] = entry
            } else if (prev.epochMillis == entry.epochMillis && entry.checkedAtMillis > prev.checkedAtMillis) {
                merged[url] = entry
            } else if (prev.epochMillis != null && entry.epochMillis != null && entry.checkedAtMillis > prev.checkedAtMillis) {
                merged[url] = entry
            }
        }
        return merged
    }
}
