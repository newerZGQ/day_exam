package com.gorden.dayexam.agent

import com.gorden.dayexam.repository.model.Answer
import com.gorden.dayexam.repository.model.Element
import com.gorden.dayexam.repository.model.QuestionDetail

/**
 * 近重复题目判定。
 *
 * 表格分段会被扩到完整题块，相邻分段可能在边界上重叠；补解析也会重新解析个别行。
 * 模型两次解析同一行时，标点、空格、填空线长度可能略有不同，逐字符比较会留下
 * “看起来几乎一样”的重复题。这里先把文本归一化（去空白、标点、题号，统一大小写），
 * 再生成稳定的去重 key。
 *
 * 归一化只影响文本；图片元素保留原始内容（图片 hash），避免把换图题误判成重复。
 */
object QuestionDedupe {
    private val NUMBERING = Regex("^\\s*[0-9０-９]{1,3}[.、．)）]\\s*")
    private val NOISE = Regex("[^0-9a-zA-Z\\u4e00-\\u9fa5]")

    fun normalize(text: String): String =
        text.lowercase()
            .replace(NUMBERING, "")
            .replace(NOISE, "")

    /** 题目的稳定去重 key：题型 + 题干 + 选项 + 答案。 */
    fun key(question: QuestionDetail): String = buildString {
        append(question.type).append('|')
        append(elementKey(question.body)).append('|')
        for (option in question.options) {
            append(elementKey(option.element)).append('|')
        }
        append(answerKey(question.answer))
    }

    fun sameQuestion(first: QuestionDetail, second: QuestionDetail): Boolean =
        key(first) == key(second)

    private fun elementKey(elements: List<Element>): String =
        elements.joinToString("") { element ->
            if (element.elementType == Element.TEXT) {
                normalize(element.content)
            } else {
                // 图片等非文本元素用原始内容（哈希）参与比较
                "#${element.elementType}:${element.content}"
            }
        }

    private fun answerKey(answer: Answer): String =
        "${answer.tfAnswer}|${answer.optionAnswer.joinToString(",")}|" +
            elementKey(answer.commonAnswer)
}
