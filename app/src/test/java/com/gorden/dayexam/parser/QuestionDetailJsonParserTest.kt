package com.gorden.dayexam.parser

import com.gorden.dayexam.repository.model.QuestionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuestionDetailJsonParserTest {

    @Test
    fun `table header row is not treated as a question`() {
        val json =
            """
            [
              {
                "type": 3,
                "body": [
                  {"elementType": 0, "content": "Topic | OptionList | Result | Explain | Type | Chapter"}
                ],
                "options": [
                  {"element": [{"elementType": 0, "content": "A"}]},
                  {"element": [{"elementType": 0, "content": "B"}]}
                ],
                "answer": {"optionAnswer": [0]}
              }
            ]
            """.trimIndent()
        assertTrue(QuestionDetailJsonParser.parse(json)!!.isEmpty())
    }

    @Test
    fun `question that starts with the word 题目 is kept`() {
        val json =
            """
            [
              {
                "type": 3,
                "body": [{"elementType": 0, "content": "题目要求：根据材料选出下列说法正确的选项"}],
                "options": [
                  {"element": [{"elementType": 0, "content": "甲"}]},
                  {"element": [{"elementType": 0, "content": "乙"}]}
                ],
                "answer": {"optionAnswer": [0]}
              }
            ]
            """.trimIndent()
        assertEquals(1, QuestionDetailJsonParser.parse(json)!!.size)
    }

    @Test
    fun `normal question is kept`() {
        val json =
            """
            [
              {
                "type": 3,
                "body": [{"elementType": 0, "content": "以下哪个选项是正确的？"}],
                "options": [
                  {"element": [{"elementType": 0, "content": "甲"}]},
                  {"element": [{"elementType": 0, "content": "乙"}]}
                ],
                "answer": {"optionAnswer": [0]}
              }
            ]
            """.trimIndent()
        val questions = QuestionDetailJsonParser.parse(json)!!
        assertEquals(1, questions.size)
        assertEquals(QuestionType.SINGLE_CHOICE, questions.first().type)
    }
}
