package com.nxredux.cloudsync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nxredux.mobile.runner.CoreRegistry
import com.nxredux.mobile.ui.Listed
import com.nxredux.mobile.ui.nx.LocalNxColors
import com.nxredux.mobile.ui.nx.LocalNxFont

sealed interface ConsoleFilter {
    val label: String

    data object All : ConsoleFilter {
        override val label: String = "All"
    }

    data object OnDevice : ConsoleFilter {
        override val label: String = "On Device"
    }

    data object Top50 : ConsoleFilter {
        override val label: String = "Top 50"
    }

    data object Top100 : ConsoleFilter {
        override val label: String = "Top 100"
    }

    data object Top250 : ConsoleFilter {
        override val label: String = "Top 250"
    }

    data object HiddenGems : ConsoleFilter {
        override val label: String = "Hidden Gems"
    }

    data class Studio(override val label: String, val matchLower: String) : ConsoleFilter

    data object TwoPlayer : ConsoleFilter {
        override val label: String = "2-Player"
    }

    data class Genre(override val label: String) : ConsoleFilter

    data object OtherGenres : ConsoleFilter {
        override val label: String = "Other Genres"
    }
}

private val PRIMARY_GENRES = listOf(
    "Platformer",
    "Sports",
    "RPG",
    "Shooter",
    "Beat 'em Up",
    "Racing",
    "Puzzle",
    "Action",
    "Fighting",
    "Adventure",
    "Strategy",
)

private val PRIMARY_GENRE_SET = PRIMARY_GENRES.toSet()

private val NINTENDO_TAGS = setOf("FC", "FDS", "SFC", "SUPA", "N64", "GB", "GBC", "GBA", "NDS", "GC", "WII", "3DS", "VB", "PKM")
private val SEGA_TAGS = setOf("MD", "SEGACD", "32X", "SMS", "GG", "SG1000", "DC", "SATURN")
private val SONY_TAGS = setOf("PS", "PSX", "PSP", "PS2")

private fun matchesStudio(entry: Listed, matchLower: String): Boolean {
    val dev = entry.game.developer?.lowercase().orEmpty()
    val pub = entry.game.publisher?.lowercase().orEmpty()
    return matchLower in dev || matchLower in pub
}

fun buildConsoleFilters(consoleTag: String?, entries: List<Listed>): List<ConsoleFilter> {
    if (entries.isEmpty()) return emptyList()
    val out = ArrayList<ConsoleFilter>()
    out += ConsoleFilter.All

    if (entries.any { !isCloudOnly(it.game) }) {
        out += ConsoleFilter.OnDevice
    }
    if (entries.any { it.game.topRank in 1..50 }) {
        out += ConsoleFilter.Top50
    }
    if (entries.any { it.game.topRank in 1..100 }) {
        out += ConsoleFilter.Top100
    }
    if (entries.any { it.game.topRank in 1..250 }) {
        out += ConsoleFilter.Top250
    }
    if (entries.any { it.game.isHiddenGem }) {
        out += ConsoleFilter.HiddenGems
    }

    val cTag = consoleTag?.let { CoreRegistry.consoleTag(it) }
    val firstParty = when (cTag) {
        in NINTENDO_TAGS -> ConsoleFilter.Studio("Nintendo", "nintendo")
        in SEGA_TAGS -> ConsoleFilter.Studio("Sega", "sega")
        in SONY_TAGS -> ConsoleFilter.Studio("Sony", "sony")
        else -> null
    }
    if (firstParty != null && entries.any { matchesStudio(it, firstParty.matchLower) }) {
        out += firstParty
    }
    for ((label, match) in listOf("Capcom" to "capcom", "Konami" to "konami", "SNK" to "snk")) {
        if (entries.any { matchesStudio(it, match) }) {
            out += ConsoleFilter.Studio(label, match)
        }
    }

    if (entries.any { (it.game.maxPlayers ?: 0) >= 2 }) {
        out += ConsoleFilter.TwoPlayer
    }

    val presentGenres = entries.mapNotNull { it.game.genre }.toSet()
    for (genre in PRIMARY_GENRES) {
        if (genre in presentGenres) {
            out += ConsoleFilter.Genre(genre)
        }
    }
    val hasOther = entries.any { val g = it.game.genre; g == null || g !in PRIMARY_GENRE_SET }
    if (hasOther && presentGenres.isNotEmpty()) {
        out += ConsoleFilter.OtherGenres
    }
    return out
}

fun applyConsoleFilter(entries: List<Listed>, filter: ConsoleFilter): List<Listed> = when (filter) {
    ConsoleFilter.All -> entries
    ConsoleFilter.OnDevice -> entries.filter { !isCloudOnly(it.game) }
    ConsoleFilter.Top50 -> entries.filter { it.game.topRank in 1..50 }.sortedBy { it.game.topRank }
    ConsoleFilter.Top100 -> entries.filter { it.game.topRank in 1..100 }.sortedBy { it.game.topRank }
    ConsoleFilter.Top250 -> entries.filter { it.game.topRank in 1..250 }.sortedBy { it.game.topRank }
    ConsoleFilter.HiddenGems -> entries.filter { it.game.isHiddenGem }
    is ConsoleFilter.Studio -> entries.filter { matchesStudio(it, filter.matchLower) }
    ConsoleFilter.TwoPlayer -> entries.filter { (it.game.maxPlayers ?: 0) >= 2 }
    is ConsoleFilter.Genre -> entries.filter { it.game.genre == filter.label }
    ConsoleFilter.OtherGenres -> entries.filter { val g = it.game.genre; g == null || g !in PRIMARY_GENRE_SET }
}

@Composable
fun ConsoleFilterChipBar(
    filters: List<ConsoleFilter>,
    active: ConsoleFilter,
    filteredCount: Int,
    totalCount: Int,
    onPick: (ConsoleFilter) -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: PaddingValues = PaddingValues(horizontal = 16.dp),
) {
    val colors = LocalNxColors.current
    val font = LocalNxFont.current
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LazyRow(
            modifier = Modifier.weight(1f),
            contentPadding = horizontalPadding,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(filters, key = { it.label }) { filter ->
                val selected = filter == active
                FilterChip(
                    selected = selected,
                    onClick = { onPick(filter) },
                    modifier = Modifier.height(32.dp),
                    label = {
                        Text(
                            text = filter.label,
                            fontFamily = font,
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = colors.background,
                        labelColor = colors.hint,
                        selectedContainerColor = colors.accent,
                        selectedLabelColor = colors.onAccent,
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = colors.hint.copy(alpha = 0.35f), // role: filter chip outline
                        selectedBorderColor = colors.accent,
                    ),
                )
            }
        }
        val countLabel = if (active == ConsoleFilter.All) "$totalCount" else "$filteredCount/$totalCount"
        Text(
            text = countLabel,
            fontFamily = font,
            fontSize = 11.sp,
            color = colors.hint,
            modifier = Modifier.padding(end = 16.dp),
            maxLines = 1,
        )
    }
}
