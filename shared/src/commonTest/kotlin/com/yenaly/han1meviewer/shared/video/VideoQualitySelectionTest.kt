package com.yenaly.han1meviewer.shared.video

import com.yenaly.han1meviewer.shared.model.PlaybackSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VideoQualitySelectionTest {
    private fun sources(vararg labels: String): List<PlaybackSource> =
        labels.mapIndexed { index, label ->
            PlaybackSource(label = label, url = "https://example.com/$index", isDefault = index == 0)
        }

    @Test
    fun capPicksHighestTierAtOrBelowCap() {
        val picked = selectDefaultSource(sources("2160P", "1080P", "720P", "360P"), "1080P")
        assertEquals("1080P", picked?.label)
    }

    @Test
    fun noExactTierPicksClosestBelowCapNotLowest() {
        val picked = selectDefaultSource(sources("720P", "480P", "360P"), "1080P")
        assertEquals("720P", picked?.label)
    }

    @Test
    fun allTiersAboveCapPicksClosestAbove() {
        val picked = selectDefaultSource(sources("2160P", "1440P"), "1080P")
        assertEquals("1440P", picked?.label)
    }

    @Test
    fun singleSourcePlaysAsIs() {
        assertEquals("高清", selectDefaultSource(sources("高清"), "1080P")?.label)
        assertNull(selectDefaultSource(emptyList(), "1080P"))
    }

    @Test
    fun nonNumericLabelsKeepSiteDefault() {
        // Episode lists must still start at the site's default (episode 1).
        val picked = selectDefaultSource(sources("第1集", "第2集", "第3集"), "1080P")
        assertEquals("第1集", picked?.label)
        assertEquals("HLS", selectDefaultSource(sources("HLS", "MP4"), "720P")?.label)
    }

    @Test
    fun autoMasterIsSkippedWhenTiersExist() {
        val picked = selectDefaultSource(sources("auto", "1080P", "720P"), "720P")
        assertEquals("720P", picked?.label)
    }

    @Test
    fun episodeTierLabelsStayWithinDefaultEpisode() {
        // Multi-episode tier lists: the cap picks a tier of episode 1,
        // never a higher tier belonging to a later episode.
        val picked = selectDefaultSource(
            sources(
                "蓝光1080p（需登录） · 第1集", "高清720p · 第1集", "标清480p · 第1集",
                "蓝光1080p · 第2集", "高清720p · 第2集",
            ),
            "720P",
        )
        assertEquals("高清720p · 第1集", picked?.label)
        val capped = selectDefaultSource(
            sources("标清480p · 第1集", "蓝光1080p · 第2集"),
            "1080P",
        )
        assertEquals("标清480p · 第1集", capped?.label)
    }

    @Test
    fun missingPreferenceKeepsSiteDefault() {
        assertEquals("2160P", selectDefaultSource(sources("2160P", "720P"), null)?.label)
    }
}
