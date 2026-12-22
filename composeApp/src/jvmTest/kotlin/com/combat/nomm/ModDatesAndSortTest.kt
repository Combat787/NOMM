package com.combat.nomm

import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModDatesAndSortTest {
    private fun artifact(
        version: String,
        url: String? = "https://example.com/$version.zip",
        publishedAt: String? = null,
    ): Artifact = Artifact(
        version = Version.fromString(version),
        downloadUrl = url,
        publishedAt = publishedAt,
    )

    private fun extension(
        id: String,
        displayName: String = id,
        downloadCount: Int? = null,
        uploadedAt: String? = null,
        updatedAt: String? = null,
        real: Boolean = true,
        artifacts: List<Artifact> = listOf(artifact("1.0.0", "https://example.com/$id-1.0.0.zip")),
    ): Extension = Extension(
        id = id,
        displayName = displayName,
        downloadCount = downloadCount,
        uploadedAt = uploadedAt,
        updatedAt = updatedAt,
        real = real,
        artifacts = artifacts,
    )

    @Test
    fun `parseHttpDate parses RFC 1123 and ISO fallback and rejects invalid input`() {
        assertEquals(
            Instant.parse("2026-12-19T14:30:00Z"),
            parseHttpDate("Sat, 19 Dec 2026 14:30:00 GMT")
        )
        assertEquals(
            Instant.parse("2026-12-19T14:30:00Z"),
            parseHttpDate("2026-12-19T14:30:00Z")
        )
        assertNull(parseHttpDate(""))
        assertNull(parseHttpDate("not-a-date"))
        assertNull(parseHttpDate(null))
    }

    @Test
    fun `parseIsoTimestamp handles UTC, offsets, and invalid strings`() {
        assertEquals(
            Instant.parse("2026-12-19T14:30:00Z"),
            parseIsoTimestamp("2026-12-19T14:30:00Z")
        )
        assertEquals(
            Instant.parse("2026-12-19T12:30:00Z"),
            parseIsoTimestamp("2026-12-19T14:30:00+02:00")
        )
        assertNull(parseIsoTimestamp("   "))
        assertNull(parseIsoTimestamp("garbage"))
    }

    @Test
    fun `formatModDate and formatModDateTime use YYYY-MM-DD format`() {
        val instant = Instant.parse("2026-12-19T14:30:00Z")
        assertEquals("2026-12-19", formatModDate(instant, ZoneOffset.UTC))
        assertEquals("2026-12-19 14:30", formatModDateTime(instant, ZoneOffset.UTC))
    }

    @Test
    fun `isCacheEntryFresh keeps positive entries indefinitely and expires negative entries`() {
        val t0 = 1_000_000L
        val positive = CachedUrlDate(epochMillis = 123L, checkedAtMillis = t0)
        assertTrue(isCacheEntryFresh(positive, t0 + NEGATIVE_CACHE_TTL_MILLIS * 3650))

        val negative = CachedUrlDate(epochMillis = null, checkedAtMillis = t0)
        assertTrue(isCacheEntryFresh(negative, t0 + NEGATIVE_CACHE_TTL_MILLIS - 1))
        assertFalse(isCacheEntryFresh(negative, t0 + NEGATIVE_CACHE_TTL_MILLIS))
    }

    @Test
    fun `resolveModDateInfo prefers manifest dates and normalizes order`() {
        val ext = extension(
            id = "manifest-dated",
            uploadedAt = "2026-12-19T00:00:00Z",
            updatedAt = "2026-05-01T00:00:00Z",
            artifacts = listOf(artifact("1.0.0", "https://example.com/a.zip"))
        )
        val urlCache = mapOf(
            "https://example.com/a.zip" to CachedUrlDate(
                epochMillis = Instant.parse("2020-01-01T00:00:00Z").toEpochMilli(),
                checkedAtMillis = 100L,
            )
        )
        val info = resolveModDateInfo(ext, urlCache, nowMillis = 200L)
        assertEquals(Instant.parse("2026-05-01T00:00:00Z"), info.uploadedAt)
        assertEquals(Instant.parse("2026-12-19T00:00:00Z"), info.updatedAt)
        assertTrue(info.resolved)
    }

    @Test
    fun `resolveModDateInfo handles single and multi artifact url caches`() {
        val singleUrl = "https://example.com/single.zip"
        val singleInstant = Instant.parse("2026-10-01T12:00:00Z")
        val singleExt = extension("single", artifacts = listOf(artifact("1.0.0", singleUrl)))
        val singleInfo = resolveModDateInfo(
            singleExt,
            mapOf(singleUrl to CachedUrlDate(singleInstant.toEpochMilli(), checkedAtMillis = 10L)),
            nowMillis = 20L,
        )
        assertEquals(singleInstant, singleInfo.uploadedAt)
        assertEquals(singleInstant, singleInfo.updatedAt)
        assertTrue(singleInfo.resolved)

        val oldUrl = "https://example.com/old.zip"
        val newUrl = "https://example.com/new.zip"
        val olderDate = Instant.parse("2026-02-01T00:00:00Z")
        val newerDate = Instant.parse("2026-12-19T00:00:00Z")
        val multiExt = extension(
            "multi",
            artifacts = listOf(artifact("1.0.0", oldUrl), artifact("2.0.0", newUrl))
        )
        // Intentionally swap timestamps to verify uploaded <= updated normalization.
        val multiInfo = resolveModDateInfo(
            multiExt,
            mapOf(
                oldUrl to CachedUrlDate(newerDate.toEpochMilli(), checkedAtMillis = 10L),
                newUrl to CachedUrlDate(olderDate.toEpochMilli(), checkedAtMillis = 10L),
            ),
            nowMillis = 20L,
        )
        assertEquals(olderDate, multiInfo.uploadedAt)
        assertEquals(newerDate, multiInfo.updatedAt)
        assertTrue(multiInfo.resolved)

        val partialInfo = resolveModDateInfo(
            multiExt,
            mapOf(newUrl to CachedUrlDate(newerDate.toEpochMilli(), checkedAtMillis = 10L)),
            nowMillis = 20L,
        )
        assertEquals(newerDate, partialInfo.uploadedAt)
        assertEquals(newerDate, partialInfo.updatedAt)
        assertFalse(partialInfo.resolved)
    }

    @Test
    fun `resolveModDateInfo treats non-http and empty artifacts as resolved`() {
        val noArt = extension("empty", artifacts = emptyList())
        assertTrue(resolveModDateInfo(noArt, emptyMap(), 0L).resolved)

        val nonHttp = extension("local", artifacts = listOf(artifact("1.0.0", "file:///mod.zip")))
        assertTrue(resolveModDateInfo(nonHttp, emptyMap(), 0L).resolved)
    }

    @Test
    fun `sortExtensions handles all sort types and keeps null dates last in both directions`() {
        val a = extension("a", displayName = "Zulu", downloadCount = 10)
        val b = extension("b", displayName = "alpha", downloadCount = 500)
        val c = extension("c", displayName = "Middle", downloadCount = 100)
        val d = extension("d", displayName = "NoDateHigh", downloadCount = 999)
        val e = extension("e", displayName = "NoDownloads", downloadCount = null)
        val list = listOf(a, b, c, d, e)

        val dates = mapOf(
            "a" to ModDateInfo(
                uploadedAt = Instant.parse("2026-01-01T00:00:00Z"),
                updatedAt = Instant.parse("2026-12-20T00:00:00Z"),
            ),
            "b" to ModDateInfo(
                uploadedAt = Instant.parse("2026-06-01T00:00:00Z"),
                updatedAt = Instant.parse("2026-07-01T00:00:00Z"),
            ),
            "c" to ModDateInfo(
                uploadedAt = Instant.parse("2026-03-01T00:00:00Z"),
                updatedAt = Instant.parse("2026-07-01T00:00:00Z"), // tie with b -> b has more downloads
            ),
            "d" to ModDateInfo(uploadedAt = null, updatedAt = null),
            "e" to ModDateInfo(uploadedAt = null, updatedAt = null),
        )

        assertEquals(
            listOf("d", "b", "c", "a", "e"),
            list.sortExtensions(ModSortType.DOWNLOADS, ascending = false, dates).map { it.id }
        )
        assertEquals(
            listOf("a", "c", "b", "d", "e"),
            list.sortExtensions(ModSortType.DOWNLOADS, ascending = true, dates).map { it.id }
        )
        assertEquals(
            listOf("a", "b", "c", "d", "e"),
            list.sortExtensions(ModSortType.LAST_UPDATED, ascending = false, dates).map { it.id }
        )
        assertEquals(
            listOf("b", "c", "a", "d", "e"),
            list.sortExtensions(ModSortType.LAST_UPDATED, ascending = true, dates).map { it.id }
        )
        assertEquals(
            listOf("b", "c", "a", "d", "e"),
            list.sortExtensions(ModSortType.DATE_UPLOADED, ascending = false, dates).map { it.id }
        )
        assertEquals(
            listOf("a", "c", "b", "d", "e"),
            list.sortExtensions(ModSortType.DATE_UPLOADED, ascending = true, dates).map { it.id }
        )
        assertEquals(
            listOf("b", "c", "d", "e", "a"),
            list.sortExtensions(ModSortType.NAME, ascending = true, dates).map { it.id }
        )
        assertEquals(
            listOf("a", "e", "d", "c", "b"),
            list.sortExtensions(ModSortType.NAME, ascending = false, dates).map { it.id }
        )
    }

    @Test
    fun `sync engine deduplicates urls, skips fake and manifest-dated mods, and respects cache`() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        val sharedUrl = "https://example.com/shared.zip"
        val cachedUrl = "https://example.com/cached.zip"
        val staleNegUrl = "https://example.com/neg.zip"
        val fakeUrl = "https://example.com/fake.zip"
        val datedUrl = "https://example.com/dated.zip"

        val mods = listOf(
            extension("m1", artifacts = listOf(artifact("1.0.0", sharedUrl))),
            extension("m2", artifacts = listOf(artifact("1.0.0", sharedUrl))),
            extension("m3", artifacts = listOf(artifact("1.0.0", cachedUrl))),
            extension("m4", artifacts = listOf(artifact("1.0.0", staleNegUrl))),
            extension("fake", real = false, artifacts = listOf(artifact("1.0.0", fakeUrl))),
            extension("dated", uploadedAt = "2026-01-01T00:00:00Z", artifacts = listOf(artifact("1.0.0", datedUrl))),
        )

        val now = 10_000_000L
        val initialCache = mapOf(
            cachedUrl to CachedUrlDate(Instant.parse("2026-05-01T00:00:00Z").toEpochMilli(), now),
            staleNegUrl to CachedUrlDate(null, now - 1000L), // still fresh negative entry
        )

        val engine = ModDatesSyncEngine(
            fetcher = { url ->
                calls.add(url)
                HeadDateResult.Found(Instant.parse("2026-12-19T10:00:00Z"))
            },
            nowMillis = { now },
            delayFn = {},
        )

        val firstCache = engine.sync(mods, initialCache, retryFailed = false) { _, _, _, _ -> }
        assertEquals(listOf(sharedUrl), calls.toList())
        assertEquals(Instant.parse("2026-12-19T10:00:00Z").toEpochMilli(), firstCache[sharedUrl]?.epochMillis)

        calls.clear()
        val retryCache = engine.sync(mods, firstCache, retryFailed = true) { _, _, _, _ -> }
        assertEquals(listOf(staleNegUrl), calls.toList())
        assertEquals(Instant.parse("2026-12-19T10:00:00Z").toEpochMilli(), retryCache[staleNegUrl]?.epochMillis)
    }

    @Test
    fun `sync engine falls back to one adjacent artifact when oldest or latest returns unavailable`() = runBlocking {
        val calls = ConcurrentHashMap.newKeySet<String>()
        val v1 = "https://example.com/v1.zip"
        val v2 = "https://example.com/v2.zip"
        val v3 = "https://example.com/v3.zip"
        val v4 = "https://example.com/v4.zip"

        val mod = extension(
            "fallback",
            artifacts = listOf(
                artifact("1.0.0", v1),
                artifact("2.0.0", v2),
                artifact("3.0.0", v3),
                artifact("4.0.0", v4),
            )
        )

        val engine = ModDatesSyncEngine(
            fetcher = { url ->
                calls.add(url)
                when (url) {
                    v1 -> HeadDateResult.Unavailable
                    v2 -> HeadDateResult.Found(Instant.parse("2026-03-01T00:00:00Z"))
                    v4 -> HeadDateResult.Found(Instant.parse("2026-12-19T00:00:00Z"))
                    else -> HeadDateResult.Found(Instant.parse("2026-06-01T00:00:00Z"))
                }
            },
            nowMillis = { 5_000L },
            delayFn = {},
        )

        val cache = engine.sync(listOf(mod), emptyMap()) { _, _, _, _ -> }
        assertTrue(v1 in calls && v2 in calls && v4 in calls)
        assertFalse(v3 in calls)
        assertNull(cache[v1]?.epochMillis)
        assertNotNull(cache[v2]?.epochMillis)
        val info = resolveModDateInfo(mod, cache, 5_000L)
        assertEquals(Instant.parse("2026-03-01T00:00:00Z"), info.uploadedAt)
        assertEquals(Instant.parse("2026-12-19T00:00:00Z"), info.updatedAt)
        assertTrue(info.resolved)
    }

    @Test
    fun `sync engine retries rate limit and does not negative-cache exhausted rate limit`() = runBlocking {
        val attemptsOk = AtomicInteger(0)
        val attemptsFail = AtomicInteger(0)
        val delays = CopyOnWriteArrayList<Long>()
        val okUrl = "https://example.com/ok.zip"
        val failUrl = "https://example.com/fail.zip"

        val mods = listOf(
            extension("ok", artifacts = listOf(artifact("1.0.0", okUrl))),
            extension("fail", artifacts = listOf(artifact("1.0.0", failUrl))),
        )

        val engine = ModDatesSyncEngine(
            fetcher = { url ->
                if (url == okUrl) {
                    if (attemptsOk.incrementAndGet() == 1) {
                        HeadDateResult.RateLimited(2_000L)
                    } else {
                        HeadDateResult.Found(Instant.parse("2026-12-19T00:00:00Z"))
                    }
                } else {
                    attemptsFail.incrementAndGet()
                    HeadDateResult.RateLimited(2_000L)
                }
            },
            nowMillis = { 1_000L },
            delayFn = { delays.add(it) },
            concurrency = 1,
            maxRetries = 2,
        )

        val cache = engine.sync(mods, emptyMap()) { _, _, _, _ -> }
        assertEquals(2, attemptsOk.get())
        assertEquals(3, attemptsFail.get())
        assertEquals(Instant.parse("2026-12-19T00:00:00Z").toEpochMilli(), cache[okUrl]?.epochMillis)
        assertFalse(failUrl in cache)
        assertTrue(delays.all { it == 2_000L })
    }
}
