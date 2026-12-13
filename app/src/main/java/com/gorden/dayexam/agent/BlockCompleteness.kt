package com.gorden.dayexam.agent

/**
 * Excel/表格题块的边界与完整性工具。
 *
 * `ExcelDocumentExtractor` 把每一行（合并单元格时会汇总多行）抽成一个 block，block 之间用
 * `"\n\n"` 拼接。agent 自己决定 `parse_segment` 的区间，边界可能落在某一行中间；被切断的题目
 * 按提示词约定会被跳过，于是漏题。这里提供三件事：
 *
 * 1. [blockSpans]：计算每个 block 在整段文本里的区间；
 * 2. [snapToBlocks]：把 agent 给的区间向外扩到 block 边界，避免切题；
 * 3. [missingBlocks]：找出一个区间里看起来是题目、却没有被解析结果覆盖的 block，用于补解析。
 *
 * 全部是纯函数，方便单测。
 */
data class BlockSpan(val start: Int, val end: Int, val text: String)

private val HEADER_LABELS = setOf("topic", "question", "题目", "题干", "问题", "试题")

/** block 之间用 `"\n\n"` 拼接，见 [com.gorden.dayexam.parser.extract.ExtractedDocument]。 */
fun blockSpans(blocks: List<String>): List<BlockSpan> {
    val spans = ArrayList<BlockSpan>(blocks.size)
    var offset = 0
    for (block in blocks) {
        val end = offset + block.length
        if (end > offset) {
            spans.add(BlockSpan(offset, end, block))
        }
        offset = end + 2
    }
    return spans
}

/**
 * 把 `[start, end)` 扩到完整 block：起点取「最后一个 start ≤ 入参」的 block 起点，终点取
 * 「第一个 end ≥ 入参」的 block 终点。只会向两侧扩展，因此不会在分段之间制造空隙。
 */
fun snapToBlocks(spans: List<BlockSpan>, start: Int, end: Int): Pair<Int, Int> {
    if (spans.isEmpty()) return start to end
    val snappedStart = spans.lastOrNull { it.start <= start }?.start ?: start
    // end 正好落在某个 block 起点时不再向外扩，避免把下一题也带进来。
    val snappedEnd =
        spans.firstOrNull { it.start < end && it.end >= end }?.end
            ?: spans.firstOrNull { it.start >= end }?.start
            ?: end
    return snappedStart to snappedEnd
}

/** 第一列是表头（Topic/题目…）或内容过短的 block 不是一道题。 */
fun looksLikeQuestionBlock(block: String): Boolean {
    val cells = block.split("|")
    if (cells.size < 2) return false
    val topic = cells.first().trim()
    if (topic.length < 4) return false
    return QuestionDedupe.normalize(topic) !in HEADER_LABELS
}

private val LEADING_ROW_NUMBERS = Regex("^[0-9０-９]{1,3}")

/** 去掉行首题号（01/23…）后再做统一归一化，便于比较题块第一列与模型输出的题干。 */
fun normalizeForMatch(text: String): String =
    QuestionDedupe.normalize(text.replace(LEADING_ROW_NUMBERS, ""))

/** 题块是否被某道已解析题目覆盖（用题干前缀做包含匹配，避免模型微调标点导致误判）。 */
fun isBlockRepresented(block: String, questionBodies: List<String>): Boolean {
    val topic = normalizeForMatch(block.substringBefore("|"))
    if (topic.length < 4) return true
    val probe = topic.take(8)
    return questionBodies.any { body -> normalizeForMatch(body).contains(probe) }
}

/** 返回区间内看起来像题目、但没有出现在 [questionBodies] 里的 block。 */
fun missingBlocks(
    spans: List<BlockSpan>,
    start: Int,
    end: Int,
    questionBodies: List<String>,
): List<BlockSpan> =
    spans
        .filter { it.start >= start && it.end <= end }
        .filter { looksLikeQuestionBlock(it.text) && !isBlockRepresented(it.text, questionBodies) }
