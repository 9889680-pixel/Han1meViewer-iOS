package com.yenaly.han1meviewer.shared.site

import com.yenaly.han1meviewer.shared.model.HomeSection
import kotlinx.serialization.Serializable

/**
 * One selectable entry in a site's search-filter catalog. [value] is the
 * exact string handed back through `SearchParams` (genre / sort / duration /
 * releaseDate), so the UI never needs site-specific vocabulary of its own.
 */
data class SiteCatalogOption(
    val title: String,
    val value: String,
)

/**
 * Per-site filter catalog, built from the same category/sort tables the
 * repository searches with. A dimension the site does not have stays empty
 * and the filter sheet hides it instead of showing another site's options.
 *
 * [homeSections] lists every home section in home order (fetched rails
 * first, then entry-only categories); [SiteCatalogOption.value] is the full
 * section key (`"<title>|<genre>"`). It drives both the home category grid
 * entries and the 首页栏目排序 settings list.
 */
data class SiteCatalog(
    val categories: List<SiteCatalogOption> = emptyList(),
    val sorts: List<SiteCatalogOption> = emptyList(),
    val durations: List<SiteCatalogOption> = emptyList(),
    val releaseDates: List<SiteCatalogOption> = emptyList(),
    val homeSections: List<SiteCatalogOption> = emptyList(),
) {
    fun toSnapshot(): SiteCatalogSnapshot = SiteCatalogSnapshot(
        categories = categories.map { it.toSnapshot() },
        sorts = sorts.map { it.toSnapshot() },
        durations = durations.map { it.toSnapshot() },
        releaseDates = releaseDates.map { it.toSnapshot() },
        homeSections = homeSections.map { it.toSnapshot() },
    )

    private fun SiteCatalogOption.toSnapshot(): SiteCatalogOptionSnapshot =
        SiteCatalogOptionSnapshot(title = title, value = value)
}

/**
 * Entry-only home sections for every catalog section that is not already a
 * fetched rail. Appending these to a home page keeps the site's full
 * category table reachable from home (the UI renders them as a category
 * grid) without one request per category, and a fetched rail that failed
 * or came back empty still leaves its entry behind.
 */
fun entryHomeSections(
    presentKeys: Set<String>,
    homeSections: List<SiteCatalogOption>,
): List<HomeSection> = homeSections
    .filter { it.value !in presentKeys }
    .map { HomeSection(key = it.value, title = it.title, items = emptyList()) }

@Serializable
data class SiteCatalogOptionSnapshot(
    val title: String,
    val value: String,
)

@Serializable
data class SiteCatalogSnapshot(
    private val categories: List<SiteCatalogOptionSnapshot>,
    private val sorts: List<SiteCatalogOptionSnapshot>,
    private val durations: List<SiteCatalogOptionSnapshot>,
    private val releaseDates: List<SiteCatalogOptionSnapshot>,
    private val homeSections: List<SiteCatalogOptionSnapshot>,
) {
    fun categoryCount(): Int = categories.size
    fun categoryAt(index: Int): SiteCatalogOptionSnapshot? = categories.getOrNull(index)

    fun sortCount(): Int = sorts.size
    fun sortAt(index: Int): SiteCatalogOptionSnapshot? = sorts.getOrNull(index)

    fun durationCount(): Int = durations.size
    fun durationAt(index: Int): SiteCatalogOptionSnapshot? = durations.getOrNull(index)

    fun releaseDateCount(): Int = releaseDates.size
    fun releaseDateAt(index: Int): SiteCatalogOptionSnapshot? = releaseDates.getOrNull(index)

    fun homeSectionCount(): Int = homeSections.size
    fun homeSectionAt(index: Int): SiteCatalogOptionSnapshot? = homeSections.getOrNull(index)
}

/**
 * Orders [items] by where their links first appear in a site's own home
 * page HTML, so the default home-section order follows the site's actual
 * homepage layout instead of a hardcoded table. [matchKeys] gives the
 * href fragments identifying an item (its category path or query). Items
 * never linked from the home page are omitted; callers append them in
 * table order and fall back to the table entirely when too few match.
 */
fun <T> scrapedLinkOrder(
    html: String,
    items: List<T>,
    matchKeys: (T) -> List<String>,
): List<T> {
    val hrefs = HREF_REGEX.findAll(html).map { match ->
        val raw = match.groupValues[1].ifEmpty { match.groupValues[2] }
        normalizeHref(raw)
    }.filter { it.isNotEmpty() }.toList()
    if (hrefs.isEmpty()) return emptyList()
    val keysByItem = items.map { item -> item to matchKeys(item).map(::normalizeHref) }
    val ordered = mutableListOf<T>()
    val seen = mutableSetOf<T>()
    for (href in hrefs) {
        for ((item, keys) in keysByItem) {
            if (item in seen) continue
            if (keys.any { key -> key.isNotEmpty() && hrefMatchesKey(href, key) }) {
                ordered += item
                seen += item
                break
            }
        }
    }
    return ordered
}

private val HREF_REGEX = Regex("""href\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)

/** Strips scheme/host and percent-decodes so paths compare equal. */
private fun normalizeHref(raw: String): String {
    var value = raw.trim().replace("&amp;", "&")
    val schemeEnd = value.indexOf("://")
    if (schemeEnd >= 0) {
        val pathStart = value.indexOf('/', schemeEnd + 3)
        value = if (pathStart >= 0) value.substring(pathStart) else "/"
    }
    return percentDecode(value)
}

private fun percentDecode(value: String): String {
    if (!value.contains('%')) return value
    val bytes = mutableListOf<Byte>()
    var i = 0
    while (i < value.length) {
        val hex = if (value[i] == '%' && i + 2 < value.length) {
            value.substring(i + 1, i + 3).toIntOrNull(16)
        } else {
            null
        }
        if (hex != null) {
            bytes += hex.toByte()
            i += 3
        } else {
            bytes += value[i].toString().encodeToByteArray().toList()
            i += 1
        }
    }
    return bytes.toByteArray().decodeToString()
}

/**
 * A key matches when it appears in the href with non-identifier
 * boundaries, so `c=28` does not match `c=280` and `/cn/fc2` does not
 * match `/cn/fc2x`.
 */
private fun hrefMatchesKey(href: String, key: String): Boolean {
    var from = 0
    while (true) {
        val index = href.indexOf(key, from)
        if (index < 0) return false
        val before = href.getOrNull(index - 1)
        val after = href.getOrNull(index + key.length)
        val beforeOk = before == null || before in "/?&#="
        val afterOk = after == null || after in "/?&#"
        if (beforeOk && afterOk) return true
        from = index + 1
    }
}
