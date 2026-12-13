package com.gorden.dayexam.parser.extract

import java.io.File

class TxtDocumentExtractor : DocumentExtractor {
    override val formatName: String = "text"
    override val extensions: Set<String> = setOf("txt", "md")

    override suspend fun extract(file: File): ExtractedDocument =
        ExtractedDocument(
            format = formatName,
            text = file.readText(),
            chunking = ChunkingStrategy.LINES,
        )
}
