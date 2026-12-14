package com.combat.nomm

import java.io.File
import java.nio.file.Files
import kotlin.test.*

class ModInsightsTest {
    private val root = Files.createTempDirectory("nomm-insights-test-").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun ext(
        id: String,
        displayName: String = id,
        version: Version = Version(1, 0, 0),
        extends: String? = null,
        deps: List<String> = emptyList(),
        incompats: List<String> = emptyList(),
    ) = Extension(
        id = id,
        displayName = displayName,
        artifacts = listOf(
            Artifact(
                version = version,
                extends = extends?.let { PackageReference(it) },
                dependencies = deps.map { PackageReference(it) },
                incompatibilities = incompats.map { PackageReference(it) },
            )
        ),
    )

    @Test
    fun `calculateModDiskSize excludes addons subdir to avoid double-counting`() {
        val mapsDir = File(root, "plugins/Maps").apply { mkdirs() }
        File(mapsDir, "Maps.dll").writeBytes(ByteArray(1_000))
        val koreaDir = File(mapsDir, "addons/Korea").apply { mkdirs() }
        File(koreaDir, "Korea.bin").writeBytes(ByteArray(5_000))

        val summary = computeModFootprint(
            modFiles = mapOf(
                "Maps" to mapsDir,
                "Korea" to koreaDir,
                "NOSMR" to File(root, "plugins/NOSMR").apply {
                    mkdirs()
                    File(this, "NOSMR.dll").writeBytes(ByteArray(2_000))
                },
            ),
            gameFolder = root,
        )

        assertEquals(1_000L, summary.modSizes["Maps"])
        assertEquals(5_000L, summary.modSizes["Korea"])
        assertNull(summary.modSizes["NOSMR"])
        assertEquals(6_000L, summary.totalBytes)
    }

    @Test
    fun `clearPartialDownloadsCache removes part and etag files and reports reclaimed bytes`() {
        val workDir = File(root, ".nomm").apply { mkdirs() }
        val part = File(workDir, "abc.part").apply { writeBytes(ByteArray(4_096)) }
        val etag = File(workDir, "abc.part.etag").apply { writeText("\"v1\"") }

        val expectedBytes = part.length() + etag.length()
        assertEquals(expectedBytes, calculatePartialDownloadsSize(root))
        val reclaimed = clearPartialDownloadsCache(root)

        assertEquals(expectedBytes, reclaimed)
        assertFalse(part.exists())
        assertFalse(etag.exists())
        assertEquals(0L, calculatePartialDownloadsSize(root))
    }

    @Test
    fun `sortLibraryMods sorts by name, size descending, and status`() {
        val mods = listOf(ext("b", "Bravo"), ext("a", "Alpha"), ext("c", "Charlie"))
        val installed = mapOf(
            "a" to ModMeta(id = "a", enabled = false, hasUpdate = false),
            "b" to ModMeta(id = "b", enabled = true, hasUpdate = false),
            "c" to ModMeta(id = "c", enabled = true, hasUpdate = true),
        )
        val sizes = mapOf("a" to 500L, "b" to 3_000L, "c" to 1_200L)

        assertEquals(listOf("a", "b", "c"), sortLibraryMods(mods, LibrarySortType.NAME, installed, sizes).map { it.id })
        assertEquals(listOf("b", "c", "a"), sortLibraryMods(mods, LibrarySortType.SIZE, installed, sizes).map { it.id })
        assertEquals(listOf("c", "b", "a"), sortLibraryMods(mods, LibrarySortType.STATUS, installed, sizes).map { it.id })
    }

    @Test
    fun `buildModDependencyGraph resolves nested dependencies, extends chains, add-ons, and reverse conflicts`() {
        val core = ext("CoreLib", "Core Library")
        val maps = ext("Maps", "Map Loader", deps = listOf("CoreLib"))
        val korea = ext("Korea", "Korea Map", extends = "Maps")
        val rival = ext("RivalMaps", "Rival Loader", incompats = listOf("Maps"))
        val repoMods = listOf(core, maps, korea, rival).associateBy { it.id }

        val installed = mapOf(
            "Maps" to ModMeta(id = "Maps", artifact = maps.artifacts.first(), enabled = true),
            "Korea" to ModMeta(id = "Korea", artifact = korea.artifacts.first(), enabled = true),
            "RivalMaps" to ModMeta(id = "RivalMaps", artifact = rival.artifacts.first(), enabled = true),
        )
        val sizes = mapOf("Maps" to 2_000L, "Korea" to 1_800_000_000L)

        val koreaGraph = buildModDependencyGraph(korea, null, repoMods, installed, sizes)
        assertEquals(1, koreaGraph.extendsChain.size)
        val mapsNode = koreaGraph.extendsChain.single()
        assertEquals("Maps", mapsNode.id)
        assertEquals(DependencyNodeStatus.INSTALLED_ENABLED, mapsNode.status)
        assertEquals(1, mapsNode.children.size)
        assertEquals("CoreLib", mapsNode.children.single().id)
        assertEquals(DependencyNodeStatus.MISSING, mapsNode.children.single().status)
        assertEquals(1, koreaGraph.missingDependencyCount)

        val mapsGraph = buildModDependencyGraph(maps, null, repoMods, installed, sizes)
        assertEquals(1, mapsGraph.activeConflictCount)
        assertEquals("RivalMaps", mapsGraph.incompatibilities.single().id)
        assertEquals(DependencyNodeStatus.CONFLICT_ACTIVE, mapsGraph.incompatibilities.single().status)
        assertEquals("Korea", mapsGraph.dependents.single().id)
        assertEquals(DependencyRelation.EXTENDED_BY, mapsGraph.dependents.single().relation)
        assertEquals(1_800_000_000L, mapsGraph.dependents.single().diskBytes)
    }

    @Test
    fun `buildModDependencyGraph stops safely on cyclic dependencies`() {
        val a = ext("ModA", deps = listOf("ModB"))
        val b = ext("ModB", deps = listOf("ModA"))
        val repoMods = mapOf("ModA" to a, "ModB" to b)

        val graph = buildModDependencyGraph(a, null, repoMods, emptyMap())
        val nodeB = graph.dependencies.single()
        assertEquals("ModB", nodeB.id)
        val cycleA = nodeB.children.single()
        assertEquals("ModA", cycleA.id)
        assertTrue(cycleA.isCycle)
        assertTrue(cycleA.children.isEmpty())
    }

    @Test
    fun `formatDiskSize formats bytes across units`() {
        assertEquals("512 B", formatDiskSize(512))
        assertEquals("12.5 kB", formatDiskSize(12_500))
        assertEquals("45.2 MB", formatDiskSize(45_200_000))
        assertEquals("1.86 GB", formatDiskSize(1_860_000_000))
    }
}
