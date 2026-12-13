package com.gorden.dayexam.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentOverlapTest {

    private val text = "line0\nline1\nline2\nline3\n" // 24 chars, newline at 5, 11, 17, 23

    @Test
    fun `aligns boundaries to whole lines`() {
        assertEquals(6 to 17, expandSegment(text, 7, 12, 0))
    }

    @Test
    fun `expands by overlap before aligning`() {
        assertEquals(6 to 17, expandSegment(text, 8, 14, 2))
        assertEquals(6 to 17, expandSegment(text, 8, 14, 3))
    }

    @Test
    fun `clamps to the text bounds`() {
        assertEquals(0 to 24, expandSegment(text, 1, 23, 100))
    }

    @Test
    fun `empty text keeps the range untouched`() {
        assertEquals(3 to 7, expandSegment("", 3, 7, 5))
    }

    @Test
    fun `windows still cover the whole document without gaps`() {
        val length = 10_000
        val content = buildString {
            for (index in 0 until length) {
                append(if (index % 80 == 79) '\n' else 'x')
            }
        }
        val windows = listOf(0 to 4000, 4000 to 8000, 8000 to length)
        val expanded = windows.map { (start, end) -> expandSegment(content, start, end, 500) }
        assertEquals(0, expanded.first().first)
        assertEquals(length, expanded.last().second)
        for (index in 1 until expanded.size) {
            assertTrue(expanded[index].first <= expanded[index - 1].second)
        }
    }
}
