package com.gorden.dayexam.parser.extract

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** How the extracted content should be split into model-sized chunks. */
enum class ChunkingStrategy {
    /** Plain text split by lines/characters, with overlap. */
    LINES,

    /** Self-contained blocks (for example one Excel row group) packed by size. */
    BLOCKS,
}

/**
 * Format-neutral extraction result. Adding a new file format means adding a [DocumentExtractor]
 * that returns this type; the parsing agent and prompt do not need to know the format.
 */
data class ExtractedDocument(
    val format: String,
    val text: String,
    val blocks: List<String> = emptyList(),
    val chunking: ChunkingStrategy = ChunkingStrategy.LINES,
)

interface DocumentExtractor {
    val formatName: String
    val extensions: Set<String>

    fun supports(file: File): Boolean = file.extension.lowercase() in extensions

    suspend fun extract(file: File): ExtractedDocument
}

class UnsupportedDocumentFormatException(
    format: String,
    supported: List<String>,
) : IllegalArgumentException(
    "不支持的文件格式: ${if (format.isBlank()) "未知" else ".$format"}；当前支持: " +
        supported.joinToString(", ") { ".$it" },
)

/** A supported format that could not be extracted (encrypted PDF, scanned PDF, ...). */
class DocumentExtractionException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

object DocumentExtractors {
    // 新增格式只需实现 DocumentExtractor 并在这里注册，解析 agent 不需要改。
    private val extractors: List<DocumentExtractor> =
        listOf(
            TxtDocumentExtractor(),
            DocxDocumentExtractor(),
            ExcelDocumentExtractor(),
            PdfDocumentExtractor(),
            ImageDocumentExtractor(),
        )

    val supportedExtensions: List<String> =
        extractors.flatMap { it.extensions }.distinct().sorted()

    fun find(file: File): DocumentExtractor? = extractors.firstOrNull { it.supports(file) }

    suspend fun extract(file: File): ExtractedDocument {
        val extractor =
            find(file)
                ?: throw UnsupportedDocumentFormatException(
                    file.extension,
                    supportedExtensions,
                )
        return withContext(Dispatchers.IO) { extractor.extract(file) }
    }
}
