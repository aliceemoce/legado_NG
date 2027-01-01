package io.legado.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterQualityScorerTest {

    @Test
    fun consensusClusterOutranksOutlierAndRewardsLength() {
        val body = "正道章节正文".repeat(220) + "风吹过长街，行人渐远。"
        val truncated = body.take(500)
        val outlier = "完全无关的广告页面导航内容".repeat(80)
        val results = ChapterQualityScorer.score(
            listOf(
                ChapterScoreInput("a", body, "title_exact"),
                ChapterScoreInput("b", body + "尾声。", "title_similar"),
                ChapterScoreInput("c", truncated, "title_exact"),
                ChapterScoreInput("d", outlier, "index_aligned")
            )
        ).associateBy { it.id }

        val first = results.getValue("a")
        val second = results.getValue("b")
        val short = results.getValue("c")
        val outlierResult = results.getValue("d")

        assertTrue(first.readable)
        assertEquals(1, first.clusterId)
        assertEquals(3, first.clusterSize)
        assertEquals("PASS", first.verdict)
        assertEquals(first.clusterId, second.clusterId)
        assertTrue(first.qualityScore > short.qualityScore)
        assertTrue("cluster #1 must beat unrelated outlier", first.qualityScore > outlierResult.qualityScore)
        assertEquals(2, outlierResult.clusterId)
        assertTrue(outlierResult.qualityScore < first.qualityScore)
    }

    @Test
    fun flagsAntiCrawlAndErrorPagesAndMarksUnreadable() {
        val anti = "正在手打中，请稍候。".repeat(30)
        val error = "<html>502 Bad Gateway</html>"
        val results = ChapterQualityScorer.score(
            listOf(
                ChapterScoreInput("anti", anti, "title_exact"),
                ChapterScoreInput("error", error, "title_exact")
            )
        ).associateBy { it.id }

        assertTrue("possible_anti_crawl_or_incomplete" in results.getValue("anti").flags)
        assertTrue("html_or_site_error_page" in results.getValue("error").flags)
        assertTrue("not_readable" in results.getValue("error").flags)
        assertFalse(results.getValue("error").readable)
        assertTrue(results.getValue("anti").qualityScore < 40)
    }

    @Test
    fun currentEvaluationDetectsCompleteReadableBody() {
        val body = "这是一段足够长的正常正文内容，用来代表完整章节。".repeat(60)
        val current = ChapterQualityScorer.evaluateCurrent(body)!!
        assertTrue(current.readable)
        assertTrue(current.nonSpaceChars >= 400)
        assertTrue(current.flags.isEmpty())
    }
}
