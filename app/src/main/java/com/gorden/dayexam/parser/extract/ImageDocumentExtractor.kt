package com.gorden.dayexam.parser.extract

import java.io.File

/** Images always go through DeepSeek OCR; there is no local OCR engine. */
class ImageDocumentExtractor : DocumentExtractor {
    override val formatName: String = "image"
    override val extensions: Set<String> =
        setOf("png", "jpg", "jpeg", "webp", "bmp", "tif", "tiff", "gif")

    override suspend fun extract(file: File): ExtractedDocument {
        val text = DeepSeekOcrClient.recognize(file)
        return ExtractedDocument(
            format = formatName,
            text = text,
            chunking = ChunkingStrategy.LINES,
        )
    }
}
