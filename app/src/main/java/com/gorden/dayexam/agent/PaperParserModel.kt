package com.gorden.dayexam.agent

import android.content.Context
import androidx.preference.PreferenceManager
import com.gorden.dayexam.R
import com.gorden.dayexam.repository.AiNoApiKeyException
import com.gorden.dayexam.utils.SharedPreferenceUtil
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.openai.ChatCompletions
import com.google.adk.kt.types.HttpOptions
import kotlin.time.Duration.Companion.seconds

/**
 * Builds the model used by the paper-parsing ADK agent.
 *
 * The agent runs locally, while inference uses the cloud model selected in settings through its
 * OpenAI-compatible Chat Completions endpoint.
 */
object PaperParserModel {
    private const val DEEPSEEK_BASE_URL = "https://api.deepseek.com"
    private const val DEEPSEEK_MODEL = "deepseek-chat"
    private const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai/"
    private const val GEMINI_MODEL = "gemini-2.5-flash-lite"

    fun create(context: Context): Model {
        val selectedModel =
            PreferenceManager.getDefaultSharedPreferences(context)
                .getString(context.getString(R.string.ai_model_key), "deepseek")
                ?: "deepseek"

        val (modelName, baseUrl, apiKey) =
            if (selectedModel == "gemini") {
                Triple(
                    GEMINI_MODEL,
                    GEMINI_BASE_URL,
                    SharedPreferenceUtil.getString(context.getString(R.string.gemini_api_key)),
                )
            } else {
                Triple(
                    DEEPSEEK_MODEL,
                    DEEPSEEK_BASE_URL,
                    SharedPreferenceUtil.getString(context.getString(R.string.deepseek_api_key)),
                )
            }

        if (apiKey.isBlank()) {
            throw AiNoApiKeyException("所选模型的 API Key 未配置，请先到设置中填写")
        }

        return ChatCompletions(
            name = modelName,
            apiKey = apiKey,
            httpOptions =
                HttpOptions(
                    baseUrl = baseUrl,
                    timeout = 120.seconds,
                ),
        )
    }
}
