package com.gorden.dayexam.parser.extract

import com.gorden.dayexam.ContextHolder
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.io.IOException

/**
 * Text-based PDF support. Scanned/image-only PDFs produce no text and are reported clearly;
 * OCR is a separate future extractor (or a preprocessing step before this one).
 */
class PdfDocumentExtractor : DocumentExtractor {
    override val formatName: String = "pdf"
    override val extensions: Set<String> = setOf("pdf")

    override suspend fun extract(file: File): ExtractedDocument {
        ensurePdfBoxInitialized()

        val text =
            try {
                PDDocument.load(file).use { document ->
                    if (document.isEncrypted) {
                        throw DocumentExtractionException("PDF 已加密，暂不支持需要密码的文件")
                    }
                    PDFTextStripper()
                        .apply { sortByPosition = true }
                        .getText(document)
                }
            } catch (e: InvalidPasswordException) {
                throw DocumentExtractionException("PDF 已加密，暂不支持需要密码的文件", e)
            } catch (e: IOException) {
                throw DocumentExtractionException("PDF 文本提取失败: ${e.message}", e)
            }

        val normalized =
            text
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace('\u000C', '\n')

        if (normalized.isBlank()) {
            // Scanned PDF: fall back to DeepSeek's page-level OCR.
            val ocrText = DeepSeekOcrClient.recognize(file)
            return ExtractedDocument(
                format = formatName,
                text = ocrText,
                chunking = ChunkingStrategy.LINES,
            )
        }
        return ExtractedDocument(
            format = formatName,
            text = normalized,
            chunking = ChunkingStrategy.LINES,
        )
    }

    @Synchronized
    private fun ensurePdfBoxInitialized() {
        if (!initialized) {
            PDFBoxResourceLoader.init(ContextHolder.application)
            initialized = true
        }
    }

    private companion object {
        private var initialized = false
    }
}
