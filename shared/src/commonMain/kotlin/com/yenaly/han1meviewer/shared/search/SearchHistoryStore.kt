package com.yenaly.han1meviewer.shared.search

import app.cash.sqldelight.coroutines.asFlow
import com.yenaly.han1meviewer.shared.db.Han1meDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class SearchHistoryStore(
    private val database: Han1meDatabase,
    private val siteId: String = "hanime1",
) {
    private fun scoped(keyword: String): String = "$siteId\u001F$keyword"

    fun recent(limit: Long): List<SearchHistoryItem> {
        return database.searchHistoryQueries.selectRecent(limit * 6, ::mapHistoryItem).executeAsList()
            .filter { it.keyword.startsWith("$siteId\u001F") }
            .map { it.copy(keyword = it.keyword.removePrefix("$siteId\u001F")) }
            .take(limit.toInt())
    }

    fun recentFlow(limit: Long): Flow<List<SearchHistoryItem>> {
        return database.searchHistoryQueries.selectRecent(limit, ::mapHistoryItem)
            .asFlow()
            .map { query ->
                query.executeAsList()
                    .filter { it.keyword.startsWith("$siteId\u001F") }
                    .map { it.copy(keyword = it.keyword.removePrefix("$siteId\u001F")) }
                    .take(limit.toInt())
            }
    }

    fun record(keyword: String, filterSummary: String, filterData: String = "", searchedAtEpochMillis: Long) {
        database.transaction {
            database.searchHistoryQueries.deleteByKeyword(scoped(keyword))
            database.searchHistoryQueries.insert(
                keyword = scoped(keyword),
                filter_summary = filterSummary,
                filter_data = filterData,
                searched_at_epoch_millis = searchedAtEpochMillis,
            )
            database.searchHistoryQueries.deleteOldestBeyondLimit(MAX_RETAINED_ITEMS)
        }
    }

    fun clear() {
        database.searchHistoryQueries.deleteAll()
    }

    private fun mapHistoryItem(
        id: Long,
        keyword: String,
        filterSummary: String,
        filterData: String,
        searchedAtEpochMillis: Long,
    ): SearchHistoryItem {
        val decoded = decodeHistoryValue(keyword, filterSummary)
        return SearchHistoryItem(
            id = id,
            keyword = decoded.first,
            filterSummary = decoded.second,
            filterData = filterData,
            searchedAtEpochMillis = searchedAtEpochMillis,
        )
    }

    private fun decodeHistoryValue(rawValue: String, filterSummary: String): Pair<String, String> {
        if (filterSummary.isNotBlank()) return rawValue to filterSummary
        if (!rawValue.startsWith(HISTORY_VALUE_PREFIX)) return rawValue to ""
        val payload = rawValue.removePrefix(HISTORY_VALUE_PREFIX)
        val parts = payload.split(HISTORY_VALUE_SEPARATOR, limit = 2)
        return parts.getOrElse(0) { "" } to parts.getOrElse(1) { "" }
    }

    private companion object {
        const val HISTORY_VALUE_PREFIX = "han1me-search-v2:"
        const val HISTORY_VALUE_SEPARATOR = "\u001F"
        const val MAX_RETAINED_ITEMS = 100L
    }
}

data class SearchHistoryItem(
    val id: Long,
    val keyword: String,
    val filterSummary: String,
    val filterData: String = "",
    val searchedAtEpochMillis: Long,
)
