package com.combat.nomm

import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import nuclearoptionmodmanager.composeapp.generated.resources.Res
import nuclearoptionmodmanager.composeapp.generated.resources.close_24px
import nuclearoptionmodmanager.composeapp.generated.resources.search_24px
import org.jetbrains.compose.resources.painterResource
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

fun <T> List<T>.sortFilterByQuery(
    query: String,
    minSimilarity: Double = 0.25,
    block: (T, String) -> Pair<T, Double>
): List<T> {
    if (query.isBlank()) return this

    return this.mapNotNull {
        val result = block(it, query)
        if (result.second >= minSimilarity) result else null
    }
        .sortedByDescending { it.second }
        .map { it.first }
}

fun fuzzyPowerScore(query: String, target: String): Double {
    if (query.isEmpty()) return 1.0
    val q = query.lowercase()
    val t = target.lowercase()
    if (t == q) return 1.0
    if (t.startsWith(q)) return 0.9

    val qLen = q.length
    val tLen = t.length

    var anyWordStarts = false
    val acronymBuilder = StringBuilder()
    var nextIsStart = true

    for (char in t) {
        if (char == ' ' || char == '-' || char == '_' || char == '.') {
            nextIsStart = true
        } else if (nextIsStart) {
            acronymBuilder.append(char)
            if (t.startsWith(q, t.indexOf(char))) anyWordStarts = true
            nextIsStart = false
        }
    }

    if (anyWordStarts) return 0.85
    if (acronymBuilder.toString().contains(q)) return 0.8

    var sequenceIndex = 0
    for (i in 0 until tLen) {
        if (sequenceIndex < qLen && t[i] == q[sequenceIndex]) {
            sequenceIndex++
        }
    }
    if (sequenceIndex == qLen) return 0.7
    if (t.contains(q)) return 0.65

    val maxDist = (qLen * 0.4).toInt().coerceAtLeast(1)
    val dist = measureDamerauLevenshtein(q, t, maxDist)

    if (dist > maxDist) return 0.0
    return 0.5 * (1.0 - dist.toDouble() / max(qLen, tLen))
}

fun measureDamerauLevenshtein(source: CharSequence, target: CharSequence, threshold: Int = Int.MAX_VALUE): Int {
    val sLen = source.length
    val tLen = target.length

    if (sLen == 0) return tLen
    if (tLen == 0) return sLen
    if (abs(sLen - tLen) > threshold) return Int.MAX_VALUE

    var prevRow = IntArray(tLen + 1) { it }
    var currRow = IntArray(tLen + 1)
    var transRow = IntArray(tLen + 1)

    for (i in 1..sLen) {
        currRow[0] = i
        val sChar = source[i - 1]
        var minRowDist = i

        for (j in 1..tLen) {
            val tChar = target[j - 1]
            val cost = if (sChar == tChar) 0 else 1

            var dist = min(currRow[j - 1] + 1, prevRow[j] + 1)
            dist = min(dist, prevRow[j - 1] + cost)

            if (i > 1 && j > 1 && sChar == target[j - 2] && source[i - 2] == tChar) {
                dist = min(dist, transRow[j - 2] + cost)
            }

            currRow[j] = dist
            minRowDist = min(minRowDist, dist)
        }

        if (minRowDist > threshold) return Int.MAX_VALUE

        val temp = transRow
        transRow = prevRow
        prevRow = currRow
        currRow = temp
    }

    return prevRow[tLen]
}


val tagSynonyms = mapOf(
    "flavour" to "flavor",
    "weapons" to "weapon",
)

fun normalizeTag(tag: String): String {
    val normalized = tag.trim().lowercase()
    return tagSynonyms[normalized] ?: normalized
}

data class TagFilter(
    val tag: String,
    val label: String,
)

val excludedTagFilters = setOf("mod")

fun List<Extension>.commonTagFilters()=
    this.fold(mutableMapOf<String, MutableMap<String, Int>>()) { tagFilters, ext ->

        ext.tags.forEach { tag ->
            if (normalizeTag(tag) in excludedTagFilters) return@forEach
            val synonyms = tagFilters.getOrPut(normalizeTag(tag)) {
                mutableMapOf()
            }
            val synonymCount = synonyms.getOrDefault(tag, 0)
            synonyms[tag] = synonymCount + 1


        }
        tagFilters
    }.toList().sortedByDescending { (_, synonyms) -> 
        synonyms.values.sum()
    }.map { (tag, synonyms) ->
        TagFilter(tag, (synonyms.maxBy { it.value }.key).replaceFirstChar { it.uppercaseChar() })
    }


fun List<Extension>.filterByTags(selectedTags: Set<String>): List<Extension> {
    if (selectedTags.isEmpty()) return this
    return filter { ext -> selectedTags.all { tag -> tag in ext.tags.map { normalizeTag(it) } } }
}

enum class ModSortType(val label: String, val defaultAscending: Boolean) {
    DOWNLOADS("Downloads", false),
    LAST_UPDATED("Date Updated", false),
    DATE_UPLOADED("Date Uploaded", false),
    NAME("Name", true);
}

fun List<Extension>.sortExtensions(
    sortBy: ModSortType,
    ascending: Boolean,
    modDates: Map<String, ModDateInfo>,
): List<Extension> {
    val comparator = when (sortBy) {
        ModSortType.DOWNLOADS -> {
            val countComparator = if (ascending) {
                compareBy<Extension, Int?>(nullsLast()) { it.downloadCount }
            } else {
                compareBy<Extension, Int?>(nullsLast(reverseOrder())) { it.downloadCount }
            }
            countComparator.thenBy { it.displayName.lowercase() }
        }

        ModSortType.LAST_UPDATED -> {
            val dateComparator = if (ascending) {
                compareBy<Extension, java.time.Instant?>(nullsLast()) { modDates[it.id]?.updatedAt }
            } else {
                compareBy<Extension, java.time.Instant?>(nullsLast(reverseOrder())) { modDates[it.id]?.updatedAt }
            }
            dateComparator
                .thenBy(nullsLast(reverseOrder())) { it.downloadCount }
                .thenBy { it.displayName.lowercase() }
        }

        ModSortType.DATE_UPLOADED -> {
            val dateComparator = if (ascending) {
                compareBy<Extension, java.time.Instant?>(nullsLast()) { modDates[it.id]?.uploadedAt }
            } else {
                compareBy<Extension, java.time.Instant?>(nullsLast(reverseOrder())) { modDates[it.id]?.uploadedAt }
            }
            dateComparator
                .thenBy(nullsLast(reverseOrder())) { it.downloadCount }
                .thenBy { it.displayName.lowercase() }
        }

        ModSortType.NAME -> {
            val nameComparator = if (ascending) {
                compareBy<Extension> { it.displayName.lowercase() }
            } else {
                compareByDescending<Extension> { it.displayName.lowercase() }
            }
            nameComparator.thenBy { it.id.lowercase() }
        }
    }
    return sortedWith(comparator)
}

@Composable
fun rememberFilteredExtensions(
    allMods: List<Extension>,
    searchQuery: String,
    selectedTags: Set<String> = emptySet(),
    sortBy: ModSortType = ModSortType.DOWNLOADS,
    sortAscending: Boolean = sortBy.defaultAscending,
    modDates: Map<String, ModDateInfo> = emptyMap(),
): List<Extension> {
    val relevantDates = if (sortBy == ModSortType.LAST_UPDATED || sortBy == ModSortType.DATE_UPLOADED) {
        modDates
    } else {
        emptyMap()
    }
    return rememberFilteredList(
        allItems = allMods,
        searchQuery = searchQuery,
        selectedTags,
        sortBy,
        sortAscending,
        relevantDates,
        onBlankQuery = { items ->
            items.filterByTags(selectedTags).sortExtensions(sortBy, sortAscending, relevantDates)
        },
        onFilterQuery = { items, query ->
            items.filterByTags(selectedTags).sortFilterByQuery(query, minSimilarity = 0.3) { ext, q ->
                val nameScore = fuzzyPowerScore(q, ext.displayName)
                val idScore = fuzzyPowerScore(q, ext.id)
                val tagScore = ext.tags.maxOfOrNull { fuzzyPowerScore(q, it) } ?: 0.0
                val authorScore = ext.authors.maxOfOrNull { fuzzyPowerScore(q, it) } ?: 0.0

                val popularityFactor = log10((ext.downloadCount?.toDouble() ?: 1.0) + 1.0)
                val weightedScore =
                    ((nameScore * 5.0) + (idScore * 2.0) + (authorScore * 1.5) + tagScore) * (1.0 + (popularityFactor * 0.1))

                val lengthPenalty = if (ext.displayName.length > q.length * 3) 0.9 else 1.0
                ext to (weightedScore * lengthPenalty)
            }
        }
    )
}


fun List<ServerEntry>.applyServerFilters(
    showFavorites: Boolean,
    showModded: Boolean,
    showVanilla: Boolean,
    showUser: Boolean,
    showDedicated: Boolean,
    showPve: Boolean,
    showPvp: Boolean,
): List<ServerEntry> {
    val anyActive =
        showFavorites || showModded || showVanilla || showUser || showDedicated || showPve || showPvp
    if (!anyActive) return this
    val modGroupActive = showModded || showVanilla
    val typeGroupActive = showUser || showDedicated
    val modeGroupActive = showPve || showPvp
    return filter {
        (!showFavorites || it.isFavorite)
                && (!modGroupActive || (showModded && it.modlist != null) || (showVanilla && it.modlist == null))
                && (!typeGroupActive || (showUser && it.isLobby) || (showDedicated && !it.isLobby))
                && (!modeGroupActive || (showPvp && it.missionData?.pvpType == "1") || (showPve && it.missionData?.pvpType == "2"))
    }
}

@Composable
fun rememberFilteredServers(
    allServers: List<ServerEntry>,
    searchQuery: String,
    showUser: Boolean,
    showDedicated: Boolean,
    showPve: Boolean,
    showPvp: Boolean,
    showModded: Boolean,
    showVanilla: Boolean,
    showFavorites: Boolean,
    sortBy: SortType
): List<ServerEntry> {
    return rememberFilteredList(
        allItems = allServers,
        searchQuery = searchQuery,
        showUser,
        showDedicated,
        showPve,
        showPvp,
        showModded,
        showVanilla,
        showFavorites,
        sortBy,
        onBlankQuery = { items ->
            val servers = items.applyServerFilters(
                showFavorites = showFavorites,
                showModded = showModded,
                showVanilla = showVanilla,
                showUser = showUser,
                showDedicated = showDedicated,
                showPve = showPve,
                showPvp = showPvp,
            )

            val sorted = when (sortBy) {
                SortType.PING -> servers.sortedBy { it.info?.ping }
                SortType.PLAYERS -> servers.sortedByDescending { it.info?.players }
                SortType.DURATION -> servers.sortedByDescending { it.info?.timeLastPlayed }
            }

            sorted.sortedByDescending { it.isFavorite }
        },
        onFilterQuery = { items, query ->
            items.sortFilterByQuery(query, minSimilarity = 0.3) { entry, q ->
                val nameScore = fuzzyPowerScore(q, entry.displayName)
                val idScore = entry.info?.map?.let { fuzzyPowerScore(q, it) } ?: 0.0

                val weightedScore = ((nameScore * 5.0) + (idScore * 2.0))

                val lengthPenalty = if (entry.displayName.length > q.length * 3) 0.9 else 1.0
                entry to (weightedScore * lengthPenalty)
            }
        }
    )
}


@Composable
fun <T> rememberFilteredList(
    allItems: List<T>,
    searchQuery: String,
    vararg keys: Any?,
    debounceTime: Duration = 250.milliseconds,
    onBlankQuery: (List<T>) -> List<T>,
    onFilterQuery: (List<T>, String) -> List<T>
): List<T> {
    var filteredItems by remember { mutableStateOf(onBlankQuery(allItems)) }
    var isInitialLoad by remember { mutableStateOf(true) }

    LaunchedEffect(searchQuery, allItems, *keys) {
        if (!isInitialLoad && searchQuery.isNotEmpty()) {
            delay(debounceTime)
        }

        val results = withContext(Dispatchers.Default) {
            if (searchQuery.isBlank()) {
                onBlankQuery(allItems)
            } else {
                onFilterQuery(allItems, searchQuery)
            }
        }
        filteredItems = results
        isInitialLoad = false
    }
    return filteredItems
}


@Composable
fun RowScope.SearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier.Companion,
    placeholder: String = "Search mods...",
) {

    TextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier
            .weight(1f),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.secondary,
            unfocusedContainerColor = MaterialTheme.colorScheme.secondary,

            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,


            cursorColor = MaterialTheme.colorScheme.onSecondary,
            focusedTextColor = MaterialTheme.colorScheme.onSecondary,
            unfocusedTextColor = MaterialTheme.colorScheme.onSecondary,
        ),
        placeholder = {
            Text(
                placeholder,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondary
            )
        },
        leadingIcon = {
            Icon(
                painterResource(Res.drawable.search_24px),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondary,
            )
        },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(
                        painterResource(Res.drawable.close_24px),
                        contentDescription = "Clear",
                        tint = MaterialTheme.colorScheme.onSecondary
                    )
                }
            }
        },
        shape = MaterialTheme.shapes.small,
        singleLine = true,
    )
}