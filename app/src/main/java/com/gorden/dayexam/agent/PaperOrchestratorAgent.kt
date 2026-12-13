package com.gorden.dayexam.agent

import android.util.Log
import com.gorden.dayexam.ContextHolder
import com.gorden.dayexam.parser.ParserContext
import com.gorden.dayexam.parser.extract.ChunkingStrategy
import com.gorden.dayexam.parser.extract.DocumentExtractors
import com.gorden.dayexam.parser.extract.ExtractedDocument
import com.gorden.dayexam.repository.DataRepository
import com.gorden.dayexam.repository.model.Element
import com.gorden.dayexam.repository.model.QuestionDetail
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.models.Model
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import com.google.gson.Gson
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class ParseSegment(val start: Int, val end: Int)

/**
 * Fully agent-orchestrated import:
 * extract -> read/inspect -> choose segments -> parse segments -> dedupe -> save.
 *
 * Everything except the actual persistence is a tool; the LLM decides the order and the segment
 * boundaries. [SavePaperTool] is the only place that writes Room/files.
 */
class PaperOrchestratorAgent(
    private val filePath: String,
    private val fileHash: String,
    private val model: Model,
    private val progressCallback: (suspend (Int, Int) -> Unit)? = null,
) {
    private val session = Session()

    val saved: Boolean
        get() = session.saved

    fun buildAgent(): LlmAgent {
        val context = ContextHolder.application
        val parsePrompt = loadAssetText(context, "parse_prompt.txt")
        val questionTemplate = loadAssetText(context, "question_template.json")
        return LlmAgent(
            name = "paper_orchestrator",
            model = model,
            instruction = Instruction(ORCHESTRATOR_PROMPT),
            tools =
                listOf(
                    ExtractDocumentTool(),
                    ReadTextTool(),
                    ParseSegmentTool(parsePrompt, questionTemplate),
                    DedupeQuestionsTool(),
                    SavePaperTool(),
                ),
            maxSteps = 160,
            generateContentConfig =
                GenerateContentConfig(
                    temperature = 0.1f,
                    maxOutputTokens = 2048,
                ),
        )
    }

    private inner class Session {
        var document: ExtractedDocument? = null
        var extracted: Boolean = false
        var reads: Int = 0
        var estimatedTotal: Int = 1
        var deduped: Boolean = false
        var saved: Boolean = false
        var repairBudget: Int = MAX_TOTAL_REPAIRS
        val questions: MutableList<QuestionDetail> = mutableListOf()
        val ranges: MutableList<ParseSegment> = mutableListOf()
        val parseCalls = AtomicInteger(0)
        val segmentIndex = AtomicInteger(0)
        val parseSemaphore = Semaphore(8)
    }

    private inner class ExtractDocumentTool :
        FunctionTool(
            name = "extract_document",
            description = "抽取当前导入文件的内容，返回格式、长度、预览和题号候选位置。",
        ) {
        override fun declaration(): FunctionDeclaration =
            FunctionDeclaration(
                name = name,
                description = description,
                parameters = Schema(type = Type.OBJECT),
            )

        override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
            if (session.extracted) return documentInfo()
            val document = DocumentExtractors.extract(File(filePath))
            session.document = document
            session.extracted = true
            session.estimatedTotal =
                ((document.text.length + 1499) / 1500).coerceAtLeast(1)
            Log.d(
                TAG,
                "extract format=${document.format} chars=${document.text.length} " +
                    "estimatedSegments=${session.estimatedTotal}",
            )
            progressCallback?.invoke(0, session.estimatedTotal)
            return documentInfo()
        }

        private fun documentInfo(): Map<String, Any> {
            val document = session.document ?: return mapOf("error" to "document not extracted")
            return mapOf(
                "format" to document.format,
                "length" to document.text.length,
                "line_count" to (document.text.count { it == '\n' } + 1),
                "preview" to document.text.take(600),
                "blocks" to blockRanges(document),
                "candidates" to
                    candidateOffsets(document.text).take(120).map {
                        mapOf("offset" to it.first, "line" to it.second.take(100))
                    },
            )
        }
    }

    private inner class ReadTextTool :
        FunctionTool(
            name = "read_text",
            description = "读取文档 [offset, offset+length) 的文本，用于确认分段边界；最多读取 8 次。",
        ) {
        override fun declaration(): FunctionDeclaration =
            FunctionDeclaration(
                name = name,
                description = description,
                parameters =
                    Schema(
                        type = Type.OBJECT,
                        properties =
                            mapOf(
                                "offset" to Schema(type = Type.INTEGER),
                                "length" to Schema(type = Type.INTEGER),
                            ),
                        required = listOf("offset", "length"),
                    ),
            )

        override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
            val document = session.document ?: return mapOf("error" to "请先调用 extract_document")
            if (session.reads >= 20) return mapOf("error" to "读取次数已达上限，请开始分段解析")
            session.reads++
            val start = ((args["offset"] as? Number)?.toInt() ?: 0).coerceIn(0, document.text.length)
            val size = ((args["length"] as? Number)?.toInt() ?: 2000).coerceIn(200, 4000)
            val end = (start + size).coerceAtMost(document.text.length)
            Log.d(TAG, "read_text $start..$end (read ${session.reads}/20)")
            return mapOf(
                "offset" to start,
                "end" to end,
                "text" to document.text.substring(start, end),
            )
        }
    }

    private inner class ParseSegmentTool(
        private val parsePrompt: String,
        private val questionTemplate: String,
    ) :
        FunctionTool(
            name = "parse_segment",
            description =
                "解析 [start, end) 文本片段为题目；分段大小由你决定，但单段不能超过 " +
                    "$MAX_SEGMENT_CHARS 个字符，可并行调用。",
        ) {
        override fun declaration(): FunctionDeclaration =
            FunctionDeclaration(
                name = name,
                description = description,
                parameters =
                    Schema(
                        type = Type.OBJECT,
                        properties =
                            mapOf(
                                "start" to Schema(type = Type.INTEGER),
                                "end" to Schema(type = Type.INTEGER),
                            ),
                        required = listOf("start", "end"),
                    ),
            )

        override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
            val document = session.document ?: return mapOf("error" to "请先调用 extract_document")
            val start = (args["start"] as? Number)?.toInt() ?: return mapOf("error" to "start 缺失")
            val end = (args["end"] as? Number)?.toInt() ?: return mapOf("error" to "end 缺失")
            if (start < 0 || end > document.text.length || start >= end) {
                return mapOf("error" to "分段范围非法: $start..$end")
            }
            // 过大的片段会超出模型上下文，导致整段解析失败；让 agent 自己拆小。
            if (end - start > MAX_SEGMENT_CHARS) {
                return mapOf(
                    "error" to
                        "片段过长（${end - start} 字符），单段最多 $MAX_SEGMENT_CHARS 字符，" +
                        "请拆成多个 parse_segment 调用并保证区间连续",
                )
            }
            if (session.parseCalls.get() >= 500) {
                return mapOf("error" to "分段解析次数已达上限")
            }
            session.parseCalls.incrementAndGet()

            // 表格题块：把分段边界扩到整行，避免一行题被切断后按提示词要求跳过。
            val spans =
                if (document.chunking == ChunkingStrategy.BLOCKS) {
                    blockSpans(document.blocks)
                } else {
                    emptyList()
                }
            val (parseStart, parseEnd) =
                if (spans.isNotEmpty()) {
                    // 表格：扩到整行，避免一行题被切断
                    snapToBlocks(spans, start, end)
                } else {
                    // 普通文本：两侧补重叠并对齐整行，避免边界题被截断后跳过
                    expandSegment(document.text, start, end, SEGMENT_OVERLAP_CHARS)
                }
            if (parseStart != start || parseEnd != end) {
                Log.d(
                    TAG,
                    "expand segment $start..$end -> $parseStart..$parseEnd " +
                        "(blocks=${spans.isNotEmpty()})",
                )
            }

            return session.parseSemaphore.withPermit {
                val index = session.segmentIndex.getAndIncrement()
                val result =
                    ChunkParser.parse(
                        model = model,
                        parsePrompt = parsePrompt,
                        questionTemplate = questionTemplate,
                        chunk = document.text.substring(parseStart, parseEnd),
                        index = index,
                    )
                result.fold(
                    onSuccess = { parsed ->
                        // 表格里模型偶尔会跳过个别行（例如没有题型标记的行），按题块补解析。
                        val repaired =
                            if (spans.isEmpty()) {
                                emptyList()
                            } else {
                                repairMissingBlocks(
                                    start = parseStart,
                                    end = parseEnd,
                                    spans = spans,
                                    parsed = parsed,
                                    parsePrompt = parsePrompt,
                                    questionTemplate = questionTemplate,
                                )
                            }
                        val questions = parsed + repaired
                        synchronized(session) {
                            session.questions.addAll(questions)
                            session.ranges.add(ParseSegment(parseStart, parseEnd))
                        }
                        val done = synchronized(session) { session.ranges.size }
                        Log.d(
                            TAG,
                            "parse_segment $parseStart..$parseEnd questions=${questions.size} " +
                                "repaired=${repaired.size} segments=$done",
                        )
                        // agent 自己决定段长，done 可能超过最初的估算值，进度分母要跟着放大。
                        val total = synchronized(session) {
                            session.estimatedTotal = maxOf(session.estimatedTotal, done)
                            session.estimatedTotal
                        }
                        progressCallback?.invoke(
                            done,
                            total,
                        )
                        mapOf(
                            "count" to questions.size,
                            "repaired" to repaired.size,
                            "parsed_total" to synchronized(session) { session.questions.size },
                            "preview" to questions.firstOrNull()?.let(::questionPreview).orEmpty(),
                        )
                    },
                    onFailure = { error ->
                        mapOf("error" to (error.message ?: "parse failed"))
                    },
                )
            }
        }

        /**
         * 对区间内「看起来是题目、但没有被解析结果覆盖」的题块单独补解析。
         * 只对表格（BLOCKS）生效，且有次数上限，避免模型整段解析失败时无限补解析。
         */
        private suspend fun repairMissingBlocks(
            start: Int,
            end: Int,
            spans: List<BlockSpan>,
            parsed: List<QuestionDetail>,
            parsePrompt: String,
            questionTemplate: String,
        ): List<QuestionDetail> {
            val missing = missingBlocks(spans, start, end, parsed.map(::questionBodyText))
            if (missing.isEmpty()) return emptyList()

            val allowed =
                synchronized(session) {
                    val take = minOf(missing.size, MAX_REPAIRS_PER_SEGMENT, session.repairBudget)
                    session.repairBudget -= take
                    take
                }
            if (allowed <= 0) return emptyList()

            Log.w(
                TAG,
                "segment $start..$end parsed ${parsed.size} questions but ${missing.size} blocks " +
                    "look uncovered, retrying $allowed",
            )
            val repaired = mutableListOf<QuestionDetail>()
            missing.take(allowed).forEachIndexed { repairIndex, block ->
                val result =
                    ChunkParser.parse(
                        model = model,
                        parsePrompt = parsePrompt,
                        questionTemplate = questionTemplate,
                        chunk = block.text,
                        index = REPAIR_INDEX_BASE + repairIndex,
                    )
                result
                    .onSuccess { repaired.addAll(it) }
                    .onFailure {
                        Log.w(TAG, "repair block ${block.start}..${block.end} failed", it)
                    }
            }
            Log.d(TAG, "repair asked=$allowed parsed=${repaired.size}")
            return repaired
        }
    }

    private inner class DedupeQuestionsTool :
        FunctionTool(
            name = "dedupe_questions",
            description = "对已解析题目去重并过滤模板回显；必须在 save_paper 之前调用。",
        ) {
        override fun declaration(): FunctionDeclaration =
            FunctionDeclaration(
                name = name,
                description = description,
                parameters = Schema(type = Type.OBJECT),
            )

        override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
            if (!session.extracted) return mapOf("error" to "请先调用 extract_document")
            val before = synchronized(session) { session.questions.size }
            if (before == 0) return mapOf("error" to "没有可去重的题目，请先 parse_segment")
            synchronized(session) {
                val unique =
                    deduplicateQuestions(
                        session.questions.filterNot(::isTemplateEcho),
                    )
                session.questions.clear()
                session.questions.addAll(unique)
                session.deduped = true
            }
            val after = synchronized(session) { session.questions.size }
            Log.d(TAG, "dedupe $before -> $after")
            return mapOf("before" to before, "after" to after)
        }
    }

    private inner class SavePaperTool :
        FunctionTool(
            name = "save_paper",
            description = "校验分段覆盖后落库；这是唯一写数据库/缓存的操作。",
        ) {
        override fun declaration(): FunctionDeclaration =
            FunctionDeclaration(
                name = name,
                description = description,
                parameters = Schema(type = Type.OBJECT),
            )

        override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
            val document = session.document ?: return mapOf("error" to "请先调用 extract_document")
            if (!session.deduped) return mapOf("error" to "请先调用 dedupe_questions")
            if (session.saved) return mapOf("error" to "已经落库，请结束")
            val ranges = synchronized(session) { session.ranges.toList().sortedBy { it.start } }
            val coverageError = validateCoverage(document.text.length, ranges)
            if (coverageError != null) return mapOf("error" to coverageError)
            val questions = synchronized(session) { session.questions.toList() }
            if (questions.isEmpty()) return mapOf("error" to "没有可保存的题目")

            DataRepository.insertPaperWithHash(
                title = File(filePath).nameWithoutExtension,
                path = filePath,
                hash = fileHash,
                questionCount = questions.size,
            )
            ParserContext.saveQuestions(Gson().toJson(questions))
            session.saved = true
            Log.d(TAG, "save_paper questions=${questions.size}")
            val total = synchronized(session) {
                maxOf(session.estimatedTotal, session.ranges.size)
            }
            progressCallback?.invoke(total, total)
            return mapOf(
                "saved" to true,
                "title" to File(filePath).nameWithoutExtension,
                "questions" to questions.size,
            )
        }
    }

    private companion object {
        private const val TAG = "PaperOrchestrator"
        /** 单次 parse_segment 的字符上限，避免超出模型上下文。 */
        private const val MAX_SEGMENT_CHARS = 8_000
        /** 普通文本分段两侧的重叠字符数，避免题目被切在边界上。 */
        private const val SEGMENT_OVERLAP_CHARS = 500
        /** 单个分段里最多补解析多少个题块。 */
        private const val MAX_REPAIRS_PER_SEGMENT = 20
        /** 一次导入最多补解析多少个题块，避免模型整段失败时无限调用。 */
        private const val MAX_TOTAL_REPAIRS = 80
        /** 补解析使用的 chunk 序号起点，和正常分段区分开。 */
        private const val REPAIR_INDEX_BASE = 9_000
        private val QUESTION_START =
            Regex(
                "^\\s*(?:\\d+[.、．)]|[一二三四五六七八九十]+[、.]|第\\s*\\d+\\s*题|" +
                    "填空|单选|多选|判断|问答|Question\\s*\\d+)",
                RegexOption.IGNORE_CASE,
            )

        private val ORCHESTRATOR_PROMPT =
            """
            你是试卷导入 Agent。目标：把用户导入的文件解析成一份结构化试卷，并保存到 App 的试卷库。

            你可以使用 extract_document、read_text、parse_segment、dedupe_questions、
            save_paper 等工具。分段大小、分段边界、并行数量和重试策略由你根据文档内容判断。

            流程要求：
            1. 先调用 extract_document，拿到 length、blocks、candidates；
            2. 规划分段：所有分段必须首尾相接覆盖 [0, length)，单段不超过 8000 字符；
               有 blocks 时优先用 blocks 的 start/end 组合，没有 blocks 时按 candidates、行边界或题目边界切；
            3. 解析全部分段，不要只解析一部分；分段工具会自动处理边界（表格扩到整行、
               普通文本两侧补重叠），你不需要自己留重叠；
            4. 全部分段完成后调用 dedupe_questions，再调用 save_paper；
            5. 工具返回“片段过长”“分段必须从 0 开始”“分段必须覆盖到 N”“分段之间有空隙”时，
               按提示修正后重试，不要跳过。

            只需要保证：
            - 解析真实内容，不要编造题目；
            - 最终覆盖整份文档，不要漏掉大段；
            - 保存前先去重；
            - 只有 save_paper 会真正落库，完成后结束。
            """.trimIndent()

        private fun candidateOffsets(text: String): List<Pair<Int, String>> {
            val result = mutableListOf<Pair<Int, String>>()
            var offset = 0
            for (line in text.lines()) {
                if (QUESTION_START.containsMatchIn(line)) {
                    result.add(offset to line.trim())
                }
                offset += line.length + 1
            }
            return result
        }

        private fun validateCoverage(textLength: Int, ranges: List<ParseSegment>): String? {
            if (ranges.isEmpty()) return "还没有任何分段"
            if (ranges.first().start != 0) return "分段必须从 0 开始"
            if (ranges.last().end != textLength) return "分段必须覆盖到 $textLength"
            for (index in ranges.indices) {
                val current = ranges[index]
                if (current.start < 0 || current.end > textLength || current.start >= current.end) {
                    return "分段范围非法: ${current.start}..${current.end}"
                }
                if (index > 0) {
                    val previous = ranges[index - 1]
                    if (current.start > previous.end) {
                        return "分段之间有空隙: ${previous.end}..${current.start}"
                    }
                }
            }
            return null
        }

        private fun blockRanges(document: ExtractedDocument): List<Map<String, Any>> {
            if (document.chunking != ChunkingStrategy.BLOCKS) return emptyList()
            val result = mutableListOf<Map<String, Any>>()
            var offset = 0
            for (block in document.blocks) {
                val end = offset + block.length
                if (end > offset) {
                    result.add(
                        mapOf(
                            "start" to offset,
                            "end" to end,
                            "preview" to block.take(80),
                        )
                    )
                }
                offset = end + 2 // blocks are joined with "\n\n"
            }
            return result
        }

        private fun questionPreview(question: QuestionDetail): String =
            question.body
                .filter { it.elementType == Element.TEXT }
                .joinToString("") { it.content }
                .take(100)

        private fun questionBodyText(question: QuestionDetail): String =
            question.body
                .filter { it.elementType == Element.TEXT }
                .joinToString("") { it.content }

        private fun isTemplateEcho(question: QuestionDetail): Boolean =
            question.body.any { element ->
                element.elementType == Element.TEXT &&
                    (element.content.contains("示例题干") || element.content.contains("请勿照抄"))
            }

        /**
         * 归一化后去重。分段边界重叠、补解析都会让同一道题出现两次，模型两次输出的
         * 标点/空白/填空线长度可能不同，所以不能再用逐字符比较。
         */
        private fun deduplicateQuestions(questions: List<QuestionDetail>): List<QuestionDetail> {
            val seen = HashSet<String>(questions.size * 2)
            val unique = ArrayList<QuestionDetail>(questions.size)
            for (question in questions) {
                if (seen.add(QuestionDedupe.key(question))) {
                    unique.add(question)
                }
            }
            return unique
        }

        private fun loadAssetText(context: android.content.Context, fileName: String): String =
            context.assets.open(fileName).use { it.bufferedReader().readText() }
    }
}
