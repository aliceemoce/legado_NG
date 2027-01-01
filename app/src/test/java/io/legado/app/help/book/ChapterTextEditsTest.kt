package io.legado.app.help.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterTextEditsTest {

    @Test
    fun appliesLiteralEditsSequentiallyAndAtomically() {
        val result = ChapterTextEdits.apply(
            base = "他说道：“你好。”然后离开。",
            edits = listOf(
                ChapterTextEdit("你好", "您好"),
                ChapterTextEdit("然后离开", "随后走了")
            )
        )

        assertEquals("他说道：“您好。”随后走了。", result.content)
        assertEquals(2, result.applied)
        assertEquals(2, result.details.size)
    }

    @Test
    fun replaceAllReplacesEveryOccurrence() {
        val result = ChapterTextEdits.apply(
            base = "错字，错字，还是错字",
            edits = listOf(ChapterTextEdit("错字", "正字", replaceAll = true))
        )

        assertEquals("正字，正字，还是正字", result.content)
        assertEquals(3, result.details.single()["occurrences"])
    }

    @Test
    fun duplicateMatchRequiresLongerContextOrReplaceAll() {
        try {
            ChapterTextEdits.apply(
                base = "重复词在这里，重复词在那里",
                edits = listOf(ChapterTextEdit("重复词", "新词"))
            )
            assertTrue("expected duplicate match failure", false)
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("多处"))
        }
    }

    @Test
    fun missingLiteralFailsWithoutPartialMutation() {
        try {
            ChapterTextEdits.apply(
                base = "原文没有目标",
                edits = listOf(
                    ChapterTextEdit("原文", "新文"),
                    ChapterTextEdit("不存在", "替换")
                )
            )
            assertTrue("expected missing target failure", false)
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("未找到"))
        }
    }

    @Test
    fun deletionUsesEmptyReplacement() {
        val result = ChapterTextEdits.apply(
            base = "正文夹码Ｘ结尾",
            edits = listOf(ChapterTextEdit("夹码Ｘ", ""))
        )
        assertEquals("正文结尾", result.content)
    }
}
