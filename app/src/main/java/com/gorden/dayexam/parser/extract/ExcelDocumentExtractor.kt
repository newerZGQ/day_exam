package com.gorden.dayexam.parser.extract

import com.gorden.dayexam.parser.ExcelTextExtractor
import java.io.File

class ExcelDocumentExtractor : DocumentExtractor {
    override val formatName: String = "excel"
    override val extensions: Set<String> = setOf("xls", "xlsx")

    override suspend fun extract(file: File): ExtractedDocument {
        val blocks = ExcelTextExtractor.extractQuestionBlocks(file.absolutePath, preserveColumns = true)
        return ExtractedDocument(
            format = formatName,
            text = blocks.joinToString("\n\n"),
            blocks = blocks,
            chunking = ChunkingStrategy.BLOCKS,
        )
    }
}
