package eu.kanade.tachiyomi.extension.es.capibarahub

import eu.kanade.tachiyomi.source.model.Filter

class QueryFilter(title: String, val parameter: String, options: List<Pair<String, String?>>) : SelectFilter(title, options)

class ScanlatorFilter(title: String, options: List<Pair<String, String?>>) : SelectFilter(title, options)

class GenreOption(title: String, val value: String) : Filter.TriState(title)

class GenreFilter(title: String, genres: List<GenreOption>) : Filter.Group<GenreOption>(title, genres) {
    val included get() = state.filter { it.isIncluded() }.map { it.value }
    val excluded get() = state.filter { it.isExcluded() }.map { it.value }
}

abstract class SelectFilter(title: String, private val options: List<Pair<String, String?>>) : Filter.Select<String>(title, options.map { it.first }.toTypedArray()) {
    val selected get() = options[state].second
}
