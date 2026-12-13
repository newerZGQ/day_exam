package com.gorden.dayexam.parser.extract

import android.util.Log
import com.gorden.dayexam.ContextHolder
import com.gorden.dayexam.R
import com.gorden.dayexam.utils.SharedPreferenceUtil
import com.google.gson.JsonParser
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody

/**
 * DeepSeek's standalone OCR API:
 * POST https://api.deepseek.com/v1/tools/ocr
 *
 * It accepts PDF/Word/PPT/images and returns page-by-page text. For text PDFs we still prefer the
 * local PdfBox extractor (free/fast); this client is used for scanned pages and images.
 */
object DeepSeekOcrClient {
    private const val TAG = "DeepSeekOcr"
    private const val OCR_URL = "https://api.deepseek.com/v1/tools/ocr"
    private val FILE_MEDIA_TYPE = "application/octet-stream".toMediaType()

    private val client =
        OkHttpClient.Builder()
            .callTimeout(300, TimeUnit.SECONDS)
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(150, TimeUnit.SECONDS)
            .readTimeout(200, TimeUnit.SECONDS)
            .build()

    suspend fun recognize(
        file: File,
        purpose: String = "text_recognition",
    ): String = withContext(Dispatchers.IO) {
        val context = ContextHolder.application
        val apiKey = SharedPreferenceUtil.getString(context.getString(R.string.deepseek_api_key))
        if (apiKey.isBlank()) {
            throw DocumentExtractionException("需要配置 DeepSeek API Key 才能使用 OCR")
        }

        val requestBody =
            MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("purpose", purpose)
                .addFormDataPart("file", file.name, file.asRequestBody(FILE_MEDIA_TYPE))
                .build()
        val request =
            Request.Builder()
                .url(OCR_URL)
                .header("Authorization", "Bearer $apiKey")
                .post(requestBody)
                .build()

        client.newCall(request).execute().use { response ->
            val raw = response.body.string().trim()
            if (raw.isEmpty()) {
                throw DocumentExtractionException("OCR 返回为空（HTTP ${response.code}）")
            }
            val root =
                try {
                    JsonParser().parse(raw)
                } catch (e: Exception) {
                    throw DocumentExtractionException(
                        "OCR 响应不是 JSON（HTTP ${response.code}）",
                        e,
                    )
                }
            val obj =
                root.takeIf { it.isJsonObject }?.asJsonObject
                    ?: throw DocumentExtractionException("OCR 响应格式异常（HTTP ${response.code}）")

            obj.getAsJsonObject("error")?.let { error ->
                val message =
                    error.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: "未知错误"
                throw DocumentExtractionException("OCR 失败: $message")
            }
            if (!response.isSuccessful) {
                throw DocumentExtractionException("OCR 请求失败（HTTP ${response.code}）")
            }

            val pages =
                obj.getAsJsonArray("pages")
                    ?: throw DocumentExtractionException("OCR 响应缺少 pages")
            val pageTexts =
                pages
                    .mapNotNull { element ->
                        val page = element.takeIf { it.isJsonObject }?.asJsonObject
                            ?: return@mapNotNull null
                        val index =
                            page.get("index")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                        val text =
                            page.get("text")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                        if (page.get("finish_reason")?.takeIf { it.isJsonPrimitive }?.asString == "length") {
                            Log.w(TAG, "OCR page $index was truncated")
                        }
                        val cleaned = cleanOcrText(text)
                        Log.d(TAG, "ocr page=$index rawChars=${text.length} cleanedChars=${cleaned.length}")
                        index to cleaned
                    }
                    .sortedBy { it.first }

            val text = pageTexts.joinToString("\n\n") { it.second }.trim()
            if (text.isBlank()) {
                throw DocumentExtractionException("OCR 未识别出文本")
            }
            Log.d(TAG, "ocr ok pages=${pages.size()} chars=${text.length}")
            text
        }
    }

    /**
     * Page-by-page recognition includes layout tokens such as
     * `<｜ref｜>title<｜/ref｜><｜box｜>[[x1,y1,x2,y2]]<｜/box｜>`. Keep the text, drop the
     * tags and coordinates so the question parser sees plain lines.
     */
    private fun cleanOcrText(text: String): String {
        if (text.isBlank()) return ""
        var result = text
        // box tags wrap coordinates ([[x1, y1, x2, y2]]), not page text: remove the tag + coords.
        result =
            result.replace(
                Regex(
                    "<[｜|]box[｜|]>\\s*\\[\\[.*?\\]\\]\\s*<[｜|]/box[｜|]>",
                    RegexOption.DOT_MATCHES_ALL,
                ),
                "",
            )
        result = result.replace(Regex("<[｜|]/?ref[｜|]>"), "")
        result = result.replace(Regex("<[｜|][^>]*?[｜|]>"), "")
        return result
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
            .joinToString("\n") { it.trimEnd() }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }
}
