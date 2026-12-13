package com.gorden.dayexam.parser.extract

import java.io.File
import java.io.FileInputStream
import org.apache.poi.xwpf.usermodel.XWPFDocument

class DocxDocumentExtractor : DocumentExtractor {
    override val formatName: String = "docx"
    override val extensions: Set<String> = setOf("docx")

    override suspend fun extract(file: File): ExtractedDocument {
        val text = buildString {
            FileInputStream(file).use { inputStream ->
                val document = XWPFDocument(inputStream)
                document.paragraphs.forEach { paragraph ->
                    if (paragraph.text.isNotBlank()) {
                        append(paragraph.text)
                        append('\n')
                    }
                }
                document.tables.forEach { table ->
                    table.rows.forEach { row ->
                        row.tableCells.forEach { cell ->
                            if (cell.text.isNotBlank()) {
                                append(cell.text)
                                append('\n')
                            }
                        }
                    }
                }
            }
        }
        if (text.isBlank()) {
            // Image-only Word document: use DeepSeek OCR rather than returning an empty paper.
            val ocrText = DeepSeekOcrClient.recognize(file)
            return ExtractedDocument(
                format = formatName,
                text = ocrText,
                chunking = ChunkingStrategy.LINES,
            )
        }
        return ExtractedDocument(
            format = formatName,
            text = text,
            chunking = ChunkingStrategy.LINES,
        )
    }
}
