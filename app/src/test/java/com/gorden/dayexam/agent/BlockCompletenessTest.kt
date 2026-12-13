package com.gorden.dayexam.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockCompletenessTest {

    private val blocks =
        listOf(
            "Topic | OptionList | Result | Explain | Type | Chapter",
            "01习近平新时代中国特色社会主义思想 | A;;B;;C;;D | B | 职教题 | DX | ZJ-DX",
            "党的二十大报告指出判断题 | 对;;错 | Y | 竞赛题 | PD | JS-PD",
            "中国共产党的行动指南包括 | 答案一 | 竞赛题 | TK | JS-TK",
        )

    @Test
    fun `block spans follow the double-newline join`() {
        val spans = blockSpans(blocks)
        assertEquals(blocks.size, spans.size)
        assertEquals(0, spans[0].start)
        assertEquals(blocks[0].length, spans[0].end)
        assertEquals(blocks[0].length + 2, spans[1].start)
        assertEquals(spans[1].end + 2, spans[2].start)
        val text = blocks.joinToString("\n\n")
        assertEquals(text.length, spans.last().end)
        assertEquals(blocks.last(), text.substring(spans.last().start, spans.last().end))
    }

    @Test
    fun `snap expands a segment that starts and ends inside blocks`() {
        val spans = blockSpans(blocks)
        val (start, end) = snapToBlocks(spans, spans[1].start + 3, spans[2].start + 2)
        assertEquals(spans[1].start, start)
        assertEquals(spans[2].end, end)
    }

    @Test
    fun `snap keeps a segment that is already block aligned`() {
        val spans = blockSpans(blocks)
        val (start, end) = snapToBlocks(spans, spans[1].start, spans[2].end)
        assertEquals(spans[1].start, start)
        assertEquals(spans[2].end, end)
    }

    @Test
    fun `snap does not pull the next block in when end is its start`() {
        val spans = blockSpans(blocks)
        val (start, end) = snapToBlocks(spans, spans[1].start, spans[2].start)
        assertEquals(spans[1].start, start)
        assertEquals(spans[2].start, end)
    }

    @Test
    fun `snap keeps full document coverage`() {
        val spans = blockSpans(blocks)
        val (start, end) = snapToBlocks(spans, 0, spans.last().end)
        assertEquals(0, start)
        assertEquals(spans.last().end, end)
    }

    @Test
    fun `header and single-cell blocks are not questions`() {
        assertFalse(looksLikeQuestionBlock(blocks[0]))
        assertFalse(looksLikeQuestionBlock("只有题干没有分列"))
        assertTrue(looksLikeQuestionBlock(blocks[1]))
        assertTrue(looksLikeQuestionBlock(blocks[3]))
    }

    @Test
    fun `question numbering and spacing do not break matching`() {
        assertTrue(isBlockRepresented(blocks[1], listOf("01习近平新时代中国特色社会主义思想")))
        assertTrue(
            isBlockRepresented(
                blocks[1],
                listOf("习近平新时代中国特色社会主义思想（节选）"),
            )
        )
        assertTrue(isBlockRepresented(blocks[3], listOf("中国共产党的行动指南包括")))
        assertFalse(isBlockRepresented(blocks[1], listOf("完全不同的一道题")))
    }

    @Test
    fun `missing blocks lists only unparsed question rows`() {
        val spans = blockSpans(blocks)
        val start = spans.first().start
        val end = spans.last().end
        val missing =
            missingBlocks(
                spans,
                start,
                end,
                listOf("习近平新时代中国特色社会主义思想", "中国共产党的行动指南包括"),
            )
        assertEquals(1, missing.size)
        assertEquals(2, spans.indexOf(missing.first()))
    }

    @Test
    fun `missing blocks ignores rows outside the segment`() {
        val spans = blockSpans(blocks)
        val missing = missingBlocks(spans, spans[1].start, spans[1].end, emptyList())
        assertEquals(1, missing.size)
        assertEquals(spans[1].text, missing.first().text)
    }
}
