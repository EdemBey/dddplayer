package top.rootu.dddplayer.logic

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import top.rootu.dddplayer.logic.SubtitleSearch.Query

@RunWith(RobolectricTestRunner::class)
class SubtitleSearchTest {

    @Test
    fun parsesNames() {
        assertEquals(Query("The Matrix", 1999), SubtitleSearch.parseName("The.Matrix.1999.1080p.BluRay.mkv"))
        assertEquals(Query("Breaking Bad", null, 2, 3), SubtitleSearch.parseName("Breaking.Bad.S02E03.720p.mkv"))
        assertEquals(Query("Dark", null, 1, 5), SubtitleSearch.parseName("Dark 1x05"))
        assertEquals(Query("1917", 2019), SubtitleSearch.parseName("1917 (2019)"))
        assertEquals(Query("Матрица", 1999), SubtitleSearch.parseName("Матрица (1999)"))
        assertNull(SubtitleSearch.parseName("index.m3u8"))
        assertNull(SubtitleSearch.parseName("S2 / Серия 3"))
    }

    @Test
    fun episodeNameWins() {
        assertEquals(Query("Dark", null, 1, 2), SubtitleSearch.query("Secrets", "Dark.S01E02.mkv"))
    }

    @Test
    fun picksNoWrongTitle() {
        val json = JSONObject(
            """{"metas":[{"imdb_id":"tt1","name":"Dark Desire","releaseInfo":"2020"},{"imdb_id":"tt2","name":"Dark","releaseInfo":"2017"}]}"""
        )
        assertEquals("tt2" to "Dark", SubtitleSearch.pickTitle(json, Query("Dark", 2020, 1, 1)))
        assertEquals("tt1" to "Dark Desire", SubtitleSearch.pickTitle(json, Query("Тьма", 2020)))
        assertNull(SubtitleSearch.pickTitle(json, Query("Волк", 2017)))
        assertNull(SubtitleSearch.parseName("720.mp4"))
    }

    @Test
    fun asksOpenSubtitlesWithSortedParameters() {
        assertEquals(
            "episode_number=3&languages=en%2Cru&parent_tmdb_id=1396&season_number=2",
            SubtitleSearch.openSubtitlesUrl(Query("", season = 2, episode = 3, tmdb = 1396), null, listOf("ru", "en")).encodedQuery
        )
        assertEquals(
            "imdb_id=133093&languages=en",
            SubtitleSearch.openSubtitlesUrl(Query("The Matrix", 1999), "tt0133093", listOf("en")).encodedQuery
        )
        assertEquals(
            "languages=en&query=the+matrix&year=1999",
            SubtitleSearch.openSubtitlesUrl(Query("The Matrix", 1999), null, listOf("en")).encodedQuery
        )
    }

    @Test
    fun readsOpenSubtitlesAnswer() {
        val json = JSONObject(
            """{"data":[{"attributes":{"language":"en","release":"a","files":[{"file_id":7}]}},
            {"attributes":{"language":"zh-CN","release":null,"files":[{"file_id":8}]}},
            {"attributes":{"language":"ru","files":[]}}]}"""
        )
        assertEquals(listOf(8L, 7L), SubtitleSearch.parseOpenSubtitles(json, listOf("zh", "en")).map { it.id })
    }

    @Test
    fun ordersHitsByLanguageAndDropsUnreadable() {
        val json = JSONObject(
            """{"subtitles":{"items":[{"id":1,"language":"en","format":"srt","release_name":"a"},
            {"id":2,"language":"ru","format":"sub","release_name":"b"},
            {"id":3,"language":"ru","format":"srt","release_name":null}]}}"""
        )
        assertEquals(listOf(3L, 1L), SubtitleSearch.parseHits(json, listOf("ru", "en")).map { it.id })
    }
}
