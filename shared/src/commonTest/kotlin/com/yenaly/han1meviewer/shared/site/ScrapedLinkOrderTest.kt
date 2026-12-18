package com.yenaly.han1meviewer.shared.site

import kotlin.test.Test
import kotlin.test.assertEquals

class ScrapedLinkOrderTest {
    @Test
    fun ordersByFirstHomepageLinkAppearance() {
        val html = """
            <a href="/new">new</a>
            <a href="https://example.com/today-hot">hot</a>
            <a href='/fc2'>fc2</a>
            <a href="/new">again</a>
        """.trimIndent()
        val ordered = scrapedLinkOrder(html, listOf("/today-hot", "/new", "/fc2", "/siro")) {
            listOf(it)
        }
        assertEquals(listOf("/new", "/today-hot", "/fc2"), ordered)
    }

    @Test
    fun queryKeysNeedBoundaries() {
        val html = """<a href="/video?c=280">x</a><a href="/video?c=28&o=mv">y</a>"""
        val ordered = scrapedLinkOrder(html, listOf("c=28", "o=mv")) { listOf(it) }
        assertEquals(listOf("c=28", "o=mv"), ordered)
    }

    @Test
    fun percentEncodedHrefsMatchDecodedKeys() {
        val html = """<a href="/genres/%E5%B7%A8%E4%B9%B3">genre</a>"""
        val ordered = scrapedLinkOrder(html, listOf("/genres/巨乳")) { listOf(it) }
        assertEquals(listOf("/genres/巨乳"), ordered)
    }

    @Test
    fun noLinksReturnsEmptyForFallback() {
        assertEquals(
            emptyList(),
            scrapedLinkOrder("<p>no links</p>", listOf("/new")) { listOf(it) },
        )
    }
}
