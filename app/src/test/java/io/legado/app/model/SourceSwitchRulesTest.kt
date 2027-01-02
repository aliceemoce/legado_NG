package io.legado.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceSwitchRulesTest {

    private val inlineImageLine =
        "士们神<img src=\"http://x/a.png\">各异地目睹着百人<img src=\"http://x/b.png\">战的战场。"

    @Test
    fun defaultRulesEnableEveryRuleWithExistingThresholds() {
        val rules = SourceSwitchRules.DEFAULT
        assertEquals(
            setOf(
                SourceSwitchRules.FLAG_VERY_SHORT,
                SourceSwitchRules.FLAG_GARBLED,
                SourceSwitchRules.FLAG_ANTI_CRAWL_TEXT,
                SourceSwitchRules.FLAG_ERROR_PAGE,
                SourceSwitchRules.FLAG_IMAGE_SLOTS,
                SourceSwitchRules.FLAG_INLINE_MARKUP,
            ),
            rules.triggerFlags(),
        )
        assertEquals(8, rules.imageSlots.threshold)
        assertEquals(3, rules.inlineMarkup.threshold)
        assertEquals(120, rules.chapterTooShort.threshold)
    }

    @Test
    fun jsonRoundTripKeepsEveryRuleField() {
        val custom = SourceSwitchRules.DEFAULT
            .withEnabled(SourceSwitchRules.ID_IMAGE_SLOTS, false)
            .withThreshold(SourceSwitchRules.ID_IMAGE_SLOTS, 12)
            .withEnabled(SourceSwitchRules.ID_INLINE_MARKUP, false)
            .withThreshold(SourceSwitchRules.ID_CHAPTER_TOO_SHORT, 260)

        val restored = SourceSwitchRules.fromJson(custom.toJson())

        assertEquals(custom, restored)
        assertFalse(restored.imageSlots.enabled)
        assertEquals(12, restored.imageSlots.threshold)
        assertFalse(restored.inlineMarkup.enabled)
        assertEquals(260, restored.chapterTooShort.threshold)
    }

    @Test
    fun brokenJsonFallsBackToDefaults() {
        assertEquals(SourceSwitchRules.DEFAULT, SourceSwitchRules.fromJson("不是 JSON"))
        assertEquals(SourceSwitchRules.DEFAULT, SourceSwitchRules.fromJson(""))
        assertEquals(SourceSwitchRules.DEFAULT, SourceSwitchRules.fromJson(null))
        assertEquals(SourceSwitchRules.DEFAULT, SourceSwitchRules.fromJson("[]"))
    }

    @Test
    fun partialJsonKeepsDefaultsForMissingFields() {
        val restored = SourceSwitchRules.fromJson("""{"image_slots":{"enabled":false}}""")

        assertFalse(restored.imageSlots.enabled)
        assertEquals(SourceSwitchRules.DEFAULT.imageSlots.threshold, restored.imageSlots.threshold)
        assertEquals(SourceSwitchRules.DEFAULT, restored.withEnabled(
            SourceSwitchRules.ID_IMAGE_SLOTS,
            true,
        ))
    }

    @Test
    fun disablingRuleStopsItsFlag() {
        val body = inlineImageLine.repeat(20)
        val nonSpace = ChapterQualityScorer.nonSpaceCount(body)

        val enabledFlags = ChapterQualityScorer.detectFlags(
            body,
            nonSpace,
            SourceSwitchRules.DEFAULT,
        )
        val disabledFlags = ChapterQualityScorer.detectFlags(
            body,
            nonSpace,
            SourceSwitchRules.DEFAULT.withEnabled(SourceSwitchRules.ID_IMAGE_SLOTS, false),
        )

        assertTrue(enabledFlags.contains(SourceSwitchRules.FLAG_IMAGE_SLOTS))
        assertFalse(disabledFlags.contains(SourceSwitchRules.FLAG_IMAGE_SLOTS))
    }

    @Test
    fun thresholdChangeMovesTriggerPoint() {
        val body = "短正文内容".repeat(12)
        val nonSpace = ChapterQualityScorer.nonSpaceCount(body)
        val strictRules = SourceSwitchRules.DEFAULT
            .withThreshold(SourceSwitchRules.ID_CHAPTER_TOO_SHORT, nonSpace + 10)
        val looseRules = SourceSwitchRules.DEFAULT
            .withThreshold(SourceSwitchRules.ID_CHAPTER_TOO_SHORT, (nonSpace - 10).coerceAtLeast(1))

        assertTrue(
            ChapterQualityScorer.detectFlags(body, nonSpace, strictRules).contains("very_short"),
        )
        assertFalse(
            ChapterQualityScorer.detectFlags(body, nonSpace, looseRules).contains("very_short"),
        )
    }

    @Test
    fun markupThresholdChangeMovesTriggerPoint() {
        val body = "<b>加粗正文</b><strong>强调正文</strong>普通正文内容。".repeat(20)
        val nonSpace = ChapterQualityScorer.nonSpaceCount(body)
        val strictRules = SourceSwitchRules.DEFAULT
            .withThreshold(SourceSwitchRules.ID_INLINE_MARKUP, 200)
        val looseRules = SourceSwitchRules.DEFAULT
            .withThreshold(SourceSwitchRules.ID_INLINE_MARKUP, 2)

        assertFalse(
            ChapterQualityScorer.detectFlags(body, nonSpace, strictRules)
                .contains(SourceSwitchRules.FLAG_INLINE_MARKUP),
        )
        assertTrue(
            ChapterQualityScorer.detectFlags(body, nonSpace, looseRules)
                .contains(SourceSwitchRules.FLAG_INLINE_MARKUP),
        )
    }

    @Test
    fun cleanChapterProducesNoTriggerFlag() {
        val body = "这是一段足够长的正常正文内容，用来代表干净完整的章节。".repeat(60)
        val rules = SourceSwitchRules.DEFAULT
        val flags = ChapterQualityScorer.detectFlags(
            body,
            ChapterQualityScorer.nonSpaceCount(body),
            rules,
        )

        assertTrue(flags.none { it in rules.triggerFlags() })
    }
}
