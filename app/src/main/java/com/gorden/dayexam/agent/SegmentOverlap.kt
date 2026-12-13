package com.gorden.dayexam.agent

/**
 * 给分段两侧加一点重叠，并把边界对齐到整行，避免题目恰好被切在分段边界上。
 *
 * `parse_prompt.txt` 要求模型跳过被截断的题目，所以边界上的题会消失；只补重叠而不对齐行，
 * 切剩下的“半行”又可能被模型当成一道题。先按 [overlap] 向两侧扩，再把起点退到行首、
 * 终点推到行尾，这样分段边界永远落在换行处。只向外扩，不会在分段之间制造空隙。
 *
 * 单行过长（超过 [ALIGN_LIMIT] 字符）时不再强行对齐，避免一个分段被撑得过大。
 */
fun expandSegment(text: String, start: Int, end: Int, overlap: Int): Pair<Int, Int> {
    if (text.isEmpty()) return start to end
    var expandedStart = (start - overlap).coerceAtLeast(0)
    var expandedEnd = (end + overlap).coerceAtMost(text.length)
    if (expandedStart > 0) {
        val previousNewline = text.lastIndexOf('\n', expandedStart - 1)
        if (previousNewline >= 0 && expandedStart - previousNewline <= ALIGN_LIMIT) {
            expandedStart = previousNewline + 1
        }
    }
    if (expandedEnd < text.length) {
        val nextNewline = text.indexOf('\n', expandedEnd)
        if (nextNewline >= 0 && nextNewline - expandedEnd <= ALIGN_LIMIT) {
            expandedEnd = nextNewline
        }
    }
    // 起点正好落在换行上时从下一行开始，避免分段以一个空行开头。
    if (expandedStart < text.length && text[expandedStart] == '\n') {
        expandedStart += 1
    }
    return expandedStart to expandedEnd
}

private const val ALIGN_LIMIT = 1_000
