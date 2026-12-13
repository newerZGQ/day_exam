package com.gorden.dayexam.agent

import android.util.Log
import com.gorden.dayexam.parser.QuestionDetailJsonParser
import com.gorden.dayexam.repository.AiResponseParseException
import com.gorden.dayexam.repository.model.QuestionDetail
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.openai.ChatCompletionsApiException
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import java.util.UUID
import kotlinx.coroutines.CancellationException

/** One text segment -> question JSON, with one retry on parse/network failures. */
object ChunkParser {
    private const val TAG = "ChunkParser"

    suspend fun parse(
        model: Model,
        parsePrompt: String,
        questionTemplate: String,
        chunk: String,
        index: Int,
    ): Result<List<QuestionDetail>> {
        val first = runOnce(model, parsePrompt, questionTemplate, chunk, index)
        if (first.isSuccess) return first
        if (first.exceptionOrNull() is ChatCompletionsApiException) return first
        Log.w(TAG, "chunk ${index + 1} failed, retrying once", first.exceptionOrNull())
        return runOnce(model, parsePrompt, questionTemplate, chunk, index)
    }

    private suspend fun runOnce(
        model: Model,
        parsePrompt: String,
        questionTemplate: String,
        chunk: String,
        index: Int,
    ): Result<List<QuestionDetail>> {
        return try {
            val agent =
                LlmAgent(
                    name = "paper_parser_$index",
                    model = model,
                    instruction = Instruction(parsePrompt),
                    generateContentConfig =
                        GenerateContentConfig(
                            temperature = 0.1f,
                            maxOutputTokens = 8192,
                        ),
                    maxSteps = 1,
                )
            val runner =
                InMemoryRunner(
                    agent = agent,
                    appName = "paper_parser",
                    sessionService = InMemorySessionService(),
                )
            val output = StringBuilder()
            runner
                .runAsync(
                    userId = "paper-parser",
                    sessionId = "chunk-$index-${UUID.randomUUID()}",
                    newMessage =
                        Content(
                            role = Role.USER,
                            parts = listOf(Part(text = buildUserContent(questionTemplate, chunk))),
                        ),
                    runConfig = RunConfig(streamingMode = StreamingMode.NONE),
                )
                .collect { event ->
                    if (event.author != agent.name) return@collect
                    event.content?.parts?.forEach { part ->
                        if (part.thought != true) {
                            part.text?.let(output::append)
                        }
                    }
                }

            val text = output.toString()
            if (text.isBlank()) {
                return Result.failure(
                    AiResponseParseException("AI returned no content for chunk ${index + 1}"),
                )
            }
            val json = extractJsonArray(text) ?: text
            val questions =
                QuestionDetailJsonParser.parse(json)
                    ?: return Result.failure(
                        AiResponseParseException("Failed to parse JSON into QuestionDetail list"),
                    )
            Result.success(questions)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "chunk ${index + 1} failed", e)
            Result.failure(e)
        }
    }

    private fun buildUserContent(questionTemplate: String, chunk: String): String = buildString {
        append("## 各题型字段结构示例（仅示意字段，禁止照抄）\n")
        append(questionTemplate)
        append("\n\n### 待解析文档内容\n")
        append(chunk)
    }

    private fun extractJsonArray(text: String): String? {
        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        return if (start in 0 until end) text.substring(start, end + 1) else null
    }
}
