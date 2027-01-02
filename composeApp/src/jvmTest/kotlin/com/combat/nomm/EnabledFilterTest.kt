package com.combat.nomm

import kotlin.test.Test
import kotlin.test.assertEquals

class EnabledFilterTest {
    private fun extension(id: String): Extension = Extension(id = id, artifacts = emptyList())

    private fun installed(vararg states: Pair<String, Boolean?>): Map<String, ModMeta> =
        states.associate { (id, enabled) -> id to ModMeta(id = id, enabled = enabled) }

    private fun List<Extension>.ids() = map { it.id }

    @Test
    fun `filterEnabled keeps only enabled mods in their original order`() {
        val mods = listOf(extension("c"), extension("b"), extension("a"))
        val installedMods = installed("a" to true, "b" to false, "c" to true)
        assertEquals(listOf("c", "a"), mods.filterEnabled(installedMods).ids())
    }

    @Test
    fun `filterEnabled drops mods with an unknown state`() {
        assertEquals(emptyList(), listOf(extension("a")).filterEnabled(installed("a" to null)))
    }

    @Test
    fun `filterEnabled drops mods that are not installed`() {
        assertEquals(emptyList(), listOf(extension("a")).filterEnabled(emptyMap()))
    }
}
