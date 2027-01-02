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

    @Test
    fun detectsInlineImageSlotsAndIgnoresStandaloneImages() {
        val inlineLine = "士们神<img src=\"http://x/a.png\">各异地目睹着百人<img src=\"http://x/b.png\">战的战场。"
        val inlineBody = inlineLine.repeat(20)
        val standaloneBody = "这是一段足够长的正常正文，用来代表没有字图防盗的章节内容。".repeat(20) +
            "\n<img src=\"http://x/pic.png\">\n"
        val results = ChapterQualityScorer.score(
            listOf(
                ChapterScoreInput("inline", inlineBody, "title_exact"),
                ChapterScoreInput("standalone", standaloneBody, "title_exact")
            )
        ).associateBy { it.id }

        assertTrue("anti_crawl_image_slots" in results.getValue("inline").flags)
        assertFalse("anti_crawl_image_slots" in results.getValue("standalone").flags)
    }

    @Test
    fun detectsBoldAndBigMarkupButNotColor() {
        val markupBody = "<b>加粗正文</b><strong>强调正文</strong><big>放大正文</big>正文内容。".repeat(20)
        val colorBody = "<font color=\"#8b4513\">棕色对白</font><span color=\"red\">其它文字内容。</span>".repeat(20)
        val results = ChapterQualityScorer.score(
            listOf(
                ChapterScoreInput("markup", markupBody, "title_exact"),
                ChapterScoreInput("color", colorBody, "title_exact")
            )
        ).associateBy { it.id }

        assertTrue("source_inline_markup" in results.getValue("markup").flags)
        assertFalse("source_inline_markup" in results.getValue("color").flags)
    }

    @Test
    fun cleanBodyHasNoNewFlags() {
        val body = "这是一段足够长的正常正文内容，用来代表干净完整的章节。".repeat(60)
        val current = ChapterQualityScorer.evaluateCurrent(body)!!
        assertTrue(current.readable)
        assertFalse("anti_crawl_image_slots" in current.flags)
        assertFalse("source_inline_markup" in current.flags)
    }
}
