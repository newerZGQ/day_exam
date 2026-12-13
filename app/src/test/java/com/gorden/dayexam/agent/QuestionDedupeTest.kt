package com.gorden.dayexam.agent

import com.gorden.dayexam.repository.model.Answer
import com.gorden.dayexam.repository.model.Element
import com.gorden.dayexam.repository.model.OptionItems
import com.gorden.dayexam.repository.model.QuestionDetail
import com.gorden.dayexam.repository.model.QuestionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuestionDedupeTest {

    private fun text(value: String) = Element(Element.TEXT, value)

    private fun question(
        type: Int = QuestionType.SINGLE_CHOICE,
        body: List<Element> = listOf(text("以下哪个选项是正确的？")),
        options: List<String> = listOf("甲", "乙", "丙", "丁"),
        answer: List<Int> = listOf(0),
        commonAnswer: String = "",
        tfAnswer: Boolean = false,
    ): QuestionDetail =
        QuestionDetail(
            type = type,
            body = body,
            options = options.map { OptionItems(listOf(text(it))) },
            answer =
                Answer(
                    commonAnswer = if (commonAnswer.isBlank()) emptyList() else listOf(text(commonAnswer)),
                    optionAnswer = answer,
                    tfAnswer = tfAnswer,
                ),
        )

    @Test
    fun `normalize ignores spacing punctuation and blank markers`() {
        assertEquals(
            "向第个百年奋斗目标进军",
            QuestionDedupe.normalize("向第 ____ 个百年奋斗目标进军？"),
        )
        assertEquals("topicoptionlist", QuestionDedupe.normalize("Topic | OptionList"))
    }

    @Test
    fun `same question written with different punctuation is a duplicate`() {
        val first = question(body = listOf(text("以下哪个选项是正确的？")))
        val second = question(body = listOf(text("以下哪个选项是正确的")))
        assertTrue(QuestionDedupe.sameQuestion(first, second))
        assertEquals(QuestionDedupe.key(first), QuestionDedupe.key(second))
    }

    @Test
    fun `different body is not a duplicate`() {
        assertFalse(
            QuestionDedupe.sameQuestion(
                question(body = listOf(text("第一道题的题干内容"))),
                question(body = listOf(text("第二道题的题干内容"))),
            )
        )
    }

    @Test
    fun `different answer is not a duplicate`() {
        assertFalse(QuestionDedupe.sameQuestion(question(answer = listOf(0)), question(answer = listOf(1))))
    }

    @Test
    fun `different options are not a duplicate`() {
        assertFalse(
            QuestionDedupe.sameQuestion(
                question(options = listOf("甲", "乙")),
                question(options = listOf("甲", "丙")),
            )
        )
    }

    @Test
    fun `different type is not a duplicate`() {
        assertFalse(
            QuestionDedupe.sameQuestion(
                question(type = QuestionType.SINGLE_CHOICE),
                question(type = QuestionType.MULTIPLE_CHOICE),
            )
        )
    }

    @Test
    fun `different picture is not a duplicate`() {
        val first = question(body = listOf(text("看图答题"), Element(Element.PICTURE, "hash-a")))
        val second = question(body = listOf(text("看图答题"), Element(Element.PICTURE, "hash-b")))
        assertFalse(QuestionDedupe.sameQuestion(first, second))
    }
}
