package com.gorden.dayexam.parser

import com.gorden.dayexam.repository.model.Answer
import com.gorden.dayexam.repository.model.Element
import com.gorden.dayexam.repository.model.OptionItems
import com.gorden.dayexam.repository.model.QuestionDetail
import com.gorden.dayexam.repository.model.QuestionType
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Lenient parser for model output.
 *
 * The prompt asks for `Element` objects, but models occasionally return plain strings for
 * `body`/`options`/`commonAnswer`, numeric strings for indices, or letters for choice answers.
 * Strict Gson parsing used to fail the whole chunk; this parser normalizes those shapes and
 * skips only the individual malformed question.
 */
object QuestionDetailJsonParser {

    /** Returns null when the payload is not a JSON array/object at all. */
    fun parse(text: String): List<QuestionDetail>? {
        val root =
            try {
                JsonParser().parse(text)
            } catch (e: Exception) {
                return null
            }
        val array: JsonArray =
            when {
                root.isJsonArray -> root.asJsonArray
                root.isJsonObject && root.asJsonObject.get("questions")?.isJsonArray == true ->
                    root.asJsonObject.getAsJsonArray("questions")
                root.isJsonObject && root.asJsonObject.has("type") ->
                    JsonArray().apply { add(root) }
                else -> return null
            }
        return array.mapNotNull(::parseQuestion)
    }

    private fun parseQuestion(element: JsonElement): QuestionDetail? {
        if (!element.isJsonObject) return null
        val obj = element.asJsonObject
        val type = obj.int("type") ?: return null
        if (type !in QuestionType.FILL_BLANK..QuestionType.ESSAY_QUESTION) return null

        val body = parseElements(obj.get("body"))
        if (body.isEmpty()) return null

        val options = parseOptions(obj.get("options"))
        var answer = parseAnswer(obj.get("answer"))

        if (type == QuestionType.TRUE_FALSE && answer.commonAnswer.isNotEmpty()) {
            val inferred = parseBooleanText(elementsText(answer.commonAnswer))
            if (inferred != null) {
                answer = answer.copy(tfAnswer = inferred, commonAnswer = emptyList())
            }
        }
        if (type == QuestionType.SINGLE_CHOICE || type == QuestionType.MULTIPLE_CHOICE) {
            if (answer.optionAnswer.isEmpty() && answer.commonAnswer.isNotEmpty()) {
                val inferred = parseOptionString(elementsText(answer.commonAnswer))
                if (inferred.isNotEmpty()) {
                    answer = answer.copy(optionAnswer = inferred, commonAnswer = emptyList())
                }
            }
            answer =
                answer.copy(
                    optionAnswer =
                        if (options.isEmpty()) {
                            emptyList()
                        } else {
                            answer.optionAnswer.filter { it in options.indices }.distinct().sorted()
                        }
                )
        }

        val question =
            QuestionDetail(
                type = type,
                body = body,
                options = options,
                answer = answer,
            )
        return question.takeIf(::isValidQuestion)
    }

    private fun isValidQuestion(question: QuestionDetail): Boolean {
        val body = elementsText(question.body).trim()
        if (body.length < 4) return false
        if (body in INVALID_BODIES) return false
        if (isHeaderRow(body)) return false
        if (
            (question.type == QuestionType.SINGLE_CHOICE ||
                question.type == QuestionType.MULTIPLE_CHOICE) &&
                (question.options.size < 2 || question.answer.optionAnswer.isEmpty())
        ) {
            return false
        }
        return true
    }

    private fun parseElements(element: JsonElement?): List<Element> {
        if (element == null || element.isJsonNull) return emptyList()
        return when {
            element.isJsonArray -> element.asJsonArray.flatMap { parseElements(it) }
            element.isJsonPrimitive -> {
                val text = element.asString
                if (text.isBlank()) emptyList() else listOf(Element(Element.TEXT, text))
            }
            element.isJsonObject -> {
                val obj = element.asJsonObject
                if (obj.has("element")) {
                    parseElements(obj.get("element"))
                } else {
                    val content = obj.string("content") ?: obj.string("text")
                    if (content.isNullOrBlank()) {
                        emptyList()
                    } else {
                        listOf(Element(obj.int("elementType") ?: Element.TEXT, content))
                    }
                }
            }
            else -> emptyList()
        }
    }

    private fun parseOptions(element: JsonElement?): List<OptionItems> {
        if (element == null || element.isJsonNull) return emptyList()
        val items =
            if (element.isJsonArray) {
                element.asJsonArray.flatMap { parseOptionItem(it) }
            } else {
                parseOptionItem(element)
            }
        return items.filter { it.element.isNotEmpty() }
    }

    private fun parseOptionItem(element: JsonElement): List<OptionItems> {
        return when {
            element.isJsonPrimitive -> {
                val text = element.asString
                if (text.isBlank()) emptyList()
                else listOf(OptionItems(listOf(Element(Element.TEXT, text))))
            }
            element.isJsonArray -> listOf(OptionItems(parseElements(element)))
            element.isJsonObject -> {
                val obj = element.asJsonObject
                when {
                    obj.has("element") -> listOf(OptionItems(parseElements(obj.get("element"))))
                    obj.has("content") || obj.has("text") ->
                        listOf(OptionItems(parseElements(element)))
                    else ->
                        obj.entrySet().mapNotNull { (_, value) ->
                            val elements = parseElements(value)
                            if (elements.isEmpty()) null else OptionItems(elements)
                        }
                }
            }
            else -> emptyList()
        }
    }

    private fun parseAnswer(element: JsonElement?): Answer {
        if (element == null || element.isJsonNull) return Answer()
        return when {
            element.isJsonArray || element.isJsonPrimitive ->
                Answer(commonAnswer = parseElements(element))
            element.isJsonObject -> {
                val obj = element.asJsonObject
                val common = parseElements(obj.get("commonAnswer"))
                Answer(
                    commonAnswer =
                        common.ifEmpty {
                            parseElements(obj.get("answer"))
                        },
                    optionAnswer = parseOptionIndices(obj.get("optionAnswer")),
                    tfAnswer = parseBoolean(obj.get("tfAnswer")) ?: false,
                )
            }
            else -> Answer()
        }
    }

    private fun parseOptionIndices(element: JsonElement?): List<Int> {
        if (element == null || element.isJsonNull) return emptyList()
        val indices =
            when {
                element.isJsonArray -> element.asJsonArray.flatMap { parseOptionToken(it) }
                else -> parseOptionToken(element)
            }
        return indices.filter { it in 0..25 }.distinct().sorted()
    }

    private fun parseOptionToken(element: JsonElement): List<Int> {
        if (element.isJsonPrimitive) {
            val primitive = element.asJsonPrimitive
            return when {
                primitive.isNumber -> listOf(primitive.asInt)
                primitive.isBoolean -> emptyList()
                else -> parseOptionString(primitive.asString)
            }
        }
        if (element.isJsonArray) {
            return element.asJsonArray.flatMap { parseOptionToken(it) }
        }
        return emptyList()
    }

    private fun parseOptionString(value: String): List<Int> {
        if (value.isBlank()) return emptyList()
        return value
            .split(Regex("[,\\s，、;；|/]+"))
            .filter { it.isNotBlank() }
            .flatMap { token ->
                val cleaned = token.trim().trim('.', '、', ')', '）', '(', '（')
                when {
                    cleaned.matches(Regex("[A-Za-z]+")) && cleaned.length <= 26 ->
                        cleaned.uppercase().map { it - 'A' }
                    cleaned.matches(Regex("\\d+")) -> listOf(cleaned.toInt())
                    else -> emptyList()
                }
            }
    }

    private fun parseBoolean(element: JsonElement?): Boolean? {
        if (element == null || element.isJsonNull) return null
        if (element.isJsonPrimitive) {
            val primitive = element.asJsonPrimitive
            if (primitive.isBoolean) return primitive.asBoolean
            if (primitive.isNumber) return primitive.asInt != 0
            if (primitive.isString) return parseBooleanText(primitive.asString)
        }
        return null
    }

    private fun parseBooleanText(value: String): Boolean? =
        when (value.trim().lowercase()) {
            "true", "t", "yes", "y", "1", "对", "正确", "是" -> true
            "false", "f", "no", "n", "0", "错", "错误", "否" -> false
            else -> null
        }

    private fun elementsText(elements: List<Element>): String =
        elements
            .filter { it.elementType == Element.TEXT }
            .joinToString("") { it.content }

    private fun JsonObject.string(name: String): String? {
        val value = get(name) ?: return null
        if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) return null
        return value.asString
    }

    private fun JsonObject.int(name: String): Int? {
        val value = get(name) ?: return null
        if (!value.isJsonPrimitive) return null
        val primitive = value.asJsonPrimitive
        return when {
            primitive.isNumber -> primitive.asInt
            primitive.isString -> primitive.asString.trim().toIntOrNull()
            else -> null
        }
    }

    private val INVALID_BODIES = setOf("选项", "答案", "题目", "题干")

    /** 表格表头被模型当成题目输出时丢弃，避免试卷里出现一条 "Topic | OptionList | ..."。 */
    private fun isHeaderRow(body: String): Boolean {
        val tokens =
            body.lowercase()
                .split(Regex("[^0-9a-zA-Z\\u4e00-\\u9fa5]+"))
                .filter { it.isNotBlank() }
        if (tokens.isNotEmpty() && tokens.all { it in HEADER_WORDS }) return true
        val normalized = tokens.joinToString("")
        return normalized.startsWith("topic") && normalized.contains("option")
    }

    private val HEADER_WORDS =
        setOf(
            "topic", "question", "optionlist", "options", "option", "result",
            "answer", "explain", "type", "chapter",
            "题目", "题干", "选项", "答案", "解析", "题型", "章节", "问题", "试题",
        )
}
