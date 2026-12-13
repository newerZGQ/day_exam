package com.gorden.dayexam.parser

import android.util.Log
import com.gorden.dayexam.ContextHolder
import com.gorden.dayexam.agent.PaperOrchestratorAgent
import com.gorden.dayexam.agent.PaperParserModel
import com.gorden.dayexam.repository.DataRepository
import com.gorden.dayexam.utils.FileUtils
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException

/**
 * Entry point used by the import flow. The ADK orchestrator decides extraction, segmentation,
 * parsing and deduplication; the only direct persistence is the agent's save_paper tool.
 */
object AiPaperParser {
    private const val TAG = "AiPaperParser"

    fun checkExist(filePath: String): Boolean {
        val fileHash = FileUtils.generateHash(filePath)
        if (fileHash.isBlank()) {
            Log.e(TAG, "checkExist failed: blank file hash")
            return false
        }
        return DataRepository.getPaperByHash(fileHash) != null
    }

    suspend fun parseFromFile(
        filePath: String,
        progressCallback: (suspend (Int, Int) -> Unit)? = null,
    ): Result<Unit> {
        val file = File(filePath)
        if (!file.exists()) {
            return Result.failure(IllegalArgumentException("File does not exist: $filePath"))
        }

        val fileHash = FileUtils.generateHash(filePath)
        if (fileHash.isBlank()) {
            Log.e(TAG, "parseFromFile failed: blank file hash")
            return Result.failure(IllegalStateException("Failed to generate file hash"))
        }
        ParserContext.prepare(fileHash)

        val model =
            try {
                PaperParserModel.create(ContextHolder.application)
            } catch (e: Exception) {
                Log.e(TAG, "create model failed", e)
                return Result.failure(e)
            }
        val orchestrator =
            PaperOrchestratorAgent(
                filePath = filePath,
                fileHash = fileHash,
                model = model,
                progressCallback = progressCallback,
            )
        val runner =
            InMemoryRunner(
                agent = orchestrator.buildAgent(),
                appName = "paper_orchestrator",
                sessionService = InMemorySessionService(),
            )

        return try {
            runner
                .runAsync(
                    userId = "paper-orchestrator",
                    sessionId = "paper-${UUID.randomUUID()}",
                    newMessage = Content(role = Role.USER, parts = listOf(Part(text = filePath))),
                    runConfig = RunConfig(streamingMode = StreamingMode.NONE),
                )
                .collect { event ->
                    event.errorMessage?.let { Log.w(TAG, "orchestrator error: $it") }
                }
            if (orchestrator.saved) {
                Result.success(Unit)
            } else {
                Result.failure(RuntimeException("Agent 未完成落库"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "parse failed", e)
            Result.failure(e)
        }
    }
}
