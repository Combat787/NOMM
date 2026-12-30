package com.combat.nomm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GameVersionFilterTest {
    private fun artifact(version: String, gameVersion: String?): Artifact = Artifact(
        version = Version.fromString(version),
        gameVersion = gameVersion,
    )

    private fun extension(id: String, gameVersion: String?, vararg tags: String): Extension = Extension(
        id = id,
        tags = tags.toList(),
        artifacts = listOf(artifact("1.0.0", gameVersion))
    )

    private val v34 = Version(0, 34)
    private val v35 = Version(0, 35)

    private val mods = listOf(
        extension("a", "0.35", "qol"),
        extension("b", "0.35.4", "hud"),
        extension("c", "0.34.2", "qol"),
        extension("d", "0.33"),
        extension("e", null),
    )
    private val gameVersions = mods.gameVersionsById()

    @Test
    fun `gameVersionGroup ignores the patch and pads short versions`() {
        listOf("0.35", "0.35.0", "0.35.4", "0.35.1.0").forEach {
            assertEquals(v35, extension("a", it).gameVersionGroup())
        }
        assertEquals(Version(1, 0), extension("a", "1").gameVersionGroup())
    }

    @Test
    fun `gameVersionGroup uses the latest release`() {
        val mod = Extension(id = "a", artifacts = listOf(artifact("2.0.0", "0.35.4"), artifact("1.0.0", "0.34")))
        assertEquals(v35, mod.gameVersionGroup())
    }

    @Test
    fun `gameVersionGroup is null when the game version is unknown`() {
        assertNull(extension("a", null).gameVersionGroup())
        assertNull(extension("a", "not-a-version").gameVersionGroup())
        assertNull(Extension(id = "a", artifacts = emptyList()).gameVersionGroup())
    }

    @Test
    fun `filterByGameVersions returns all mods when nothing is selected`() {
        assertEquals(mods, mods.filterByGameVersions(emptySet(), gameVersions))
    }

    @Test
    fun `filterByGameVersions matches any selected version and hides unknown ones`() {
        assertEquals(listOf("a", "b"), mods.filterByGameVersions(setOf(v35), gameVersions).map { it.id })
        assertEquals(listOf("a", "b", "c"), mods.filterByGameVersions(setOf(v35, v34), gameVersions).map { it.id })
    }

    @Test
    fun `game version and tag filters combine`() {
        val filtered = mods.filterByTags(setOf("qol")).filterByGameVersions(setOf(v35), gameVersions)
        assertEquals(listOf("a"), filtered.map { it.id })
    }

    @Test
    fun `gameVersionCounts counts mods per group and skips unknown versions`() {
        assertEquals(mapOf(v35 to 2, v34 to 1, Version(0, 33) to 1), mods.gameVersionCounts(gameVersions))
    }

    @Test
    fun `gameVersionCounts only counts the given mods`() {
        assertEquals(mapOf(v35 to 1, v34 to 1), mods.filterByTags(setOf("qol")).gameVersionCounts(gameVersions))
    }

    @Test
    fun `gameVersionsById prefers the installed release over the latest one`() {
        val installed = mapOf("a" to ModMeta(id = "a", artifact = artifact("0.9.0", "0.34.2")))
        assertEquals(v34, mods.gameVersionsById(installed)["a"])
        assertEquals(v35, mods.gameVersionsById(installed)["b"])
    }

    @Test
    fun `gameVersionsById falls back to the latest release when the installed one is unknown`() {
        val installed = mapOf(
            "a" to ModMeta(id = "a"),
            "b" to ModMeta(id = "b", artifact = artifact("0.9.0", null)),
        )
        assertEquals(v35, mods.gameVersionsById(installed)["a"])
        assertEquals(v35, mods.gameVersionsById(installed)["b"])
        assertNull(mods.gameVersionsById(installed)["e"])
    }
}
