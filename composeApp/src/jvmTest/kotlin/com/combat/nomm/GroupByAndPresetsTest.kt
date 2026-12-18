package com.combat.nomm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GroupByAndPresetsTest {
    private fun ext(
        id: String,
        tags: List<String> = emptyList(),
        version: Version? = null,
        gameVersion: String? = null,
    ): Extension = Extension(
        id = id,
        tags = tags,
        artifacts = if (version != null || gameVersion != null) {
            listOf(Artifact(version = version ?: Version(1, 0, 0), gameVersion = gameVersion))
        } else {
            emptyList()
        }
    )

    @Test
    fun `groupExtensions NONE returns empty list`() {
        val mods = listOf(ext("a", tags = listOf("qol")))
        assertEquals(emptyList(), groupExtensions(mods, GroupByType.NONE, emptyMap()))
    }

    @Test
    fun `groupExtensions TAGS groups alphabetically by normalized tags and puts untagged last`() {
        val mods = listOf(
            ext("a", tags = listOf("QoL", "mod")),
            ext("b", tags = listOf("qol", "HUD")),
            ext("c", tags = listOf("mod")),
            ext("d", tags = emptyList()),
        )
        val groups = groupExtensions(mods, GroupByType.TAGS, emptyMap())
        assertEquals(listOf("HUD", "QoL", "Untagged"), groups.map { it.title })
        assertEquals(listOf("b"), groups[0].items.map { it.id })
        assertEquals(listOf("a", "b"), groups[1].items.map { it.id })
        assertEquals(listOf("c", "d"), groups[2].items.map { it.id })
    }

    @Test
    fun `groupExtensions ENABLED and DISABLED order groups appropriately`() {
        val mods = listOf(ext("a"), ext("b"), ext("c"))
        val localMods = mapOf(
            "a" to ModMeta(id = "a", enabled = true),
            "b" to ModMeta(id = "b", enabled = false),
        )

        val enabledFirst = groupExtensions(mods, GroupByType.ENABLED, localMods)
        assertEquals(listOf("Enabled", "Disabled", "Not Installed"), enabledFirst.map { it.title })
        assertEquals(listOf("a"), enabledFirst[0].items.map { it.id })
        assertEquals(listOf("b"), enabledFirst[1].items.map { it.id })
        assertEquals(listOf("c"), enabledFirst[2].items.map { it.id })

        val disabledFirst = groupExtensions(mods, GroupByType.DISABLED, localMods)
        assertEquals(listOf("Disabled", "Enabled", "Not Installed"), disabledFirst.map { it.title })
        assertEquals(listOf("b"), disabledFirst[0].items.map { it.id })
        assertEquals(listOf("a"), disabledFirst[1].items.map { it.id })
        assertEquals(listOf("c"), disabledFirst[2].items.map { it.id })
    }

    @Test
    fun `groupExtensions VERSION groups by game version descending with unknown last`() {
        val mods = listOf(
            ext("a", version = Version(1, 0, 0), gameVersion = "0.33"),
            ext("b", version = Version(2, 1, 0), gameVersion = "0.34.1"),
            ext("c", version = null, gameVersion = null),
        )
        val localMods = mapOf(
            "a" to ModMeta(id = "a", artifact = Artifact(version = Version(1, 2, 0), gameVersion = "0.35"), enabled = true)
        )

        val groups = groupExtensions(mods, GroupByType.VERSION, localMods)
        assertEquals(listOf("Game v0.35", "Game v0.34.1", "Unknown Game Version"), groups.map { it.title })
        assertEquals(listOf("a"), groups[0].items.map { it.id })
        assertEquals(listOf("b"), groups[1].items.map { it.id })
        assertEquals(listOf("c"), groups[2].items.map { it.id })
    }

    @Test
    fun `ModPresetsManager currentEnabledModIds excludes protected and disabled mods`() {
        val localMods = mapOf(
            "NOMM-Integration" to ModMeta(id = "NOMM-Integration", enabled = true),
            "NOSMR" to ModMeta(id = "NOSMR", enabled = true),
            "mod1" to ModMeta(id = "mod1", enabled = true),
            "mod2" to ModMeta(id = "mod2", enabled = false),
        )
        assertEquals(setOf("mod1"), ModPresetsManager.currentEnabledModIds(localMods))
    }

    @Test
    fun `ModPresetsManager isModified detects drift from preset`() {
        val localMods = mapOf(
            "mod1" to ModMeta(id = "mod1", enabled = true),
            "mod2" to ModMeta(id = "mod2", enabled = false),
        )
        val matching = ModPreset(name = "Combat", enabledModIds = setOf("mod1"))
        val drifted = ModPreset(name = "Combat", enabledModIds = setOf("mod1", "mod2"))

        assertFalse(ModPresetsManager.isModified(matching, localMods))
        assertTrue(ModPresetsManager.isModified(drifted, localMods))
    }
}
