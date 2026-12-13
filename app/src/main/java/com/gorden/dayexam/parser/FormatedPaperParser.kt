package com.gorden.dayexam.parser

import com.gorden.dayexam.ContextHolder
import com.gorden.dayexam.repository.model.QuestionType
import com.gorden.dayexam.repository.DataRepository
import com.gorden.dayexam.repository.model.Element
import com.gorden.dayexam.repository.model.OptionItems
import com.gorden.dayexam.repository.model.QuestionDetail
import com.google.gson.Gson
import com.gorden.dayexam.repository.model.Answer
import com.gorden.dayexam.utils.FileUtils
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.poi.xwpf.usermodel.XWPFParagraph
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.lang.StringBuilder

object FormatedPaperParser {

    /**
     * Check if a paper already exists in the database by its file hash.
     * 
     * @param filePath The absolute path to the document file to check
     * @return true if the paper already exists, false otherwise
     */
    fun checkExist(filePath: String): Boolean {
        val fileHash = FileUtils.generateHash(filePath)
        if (fileHash.isBlank()) {
            return false
        }
        val existingPaper = DataRepository.getPaperByHash(fileHash)
        
        return existingPaper != null
    }

    /**
     * Parse a file from the given path, save PaperInfo to database,
     * and cache questions as JSON with images in a hash-based folder structure.
     *
     * @param filePath The absolute path to the document file to parse
     * @return the number of parsed questions
     */
    fun parseFromFile(filePath: String): Int {
        val file = File(filePath)
        if (!file.exists()) {
            throw IllegalArgumentException("File does not exist: $filePath")
        }
        
        // Generate hash from file path
        val fileHash = FileUtils.generateHash(filePath)
        if (fileHash.isBlank()) {
            throw IllegalStateException("Failed to generate file hash")
        }
        ParserContext.prepare(fileHash)
        // Parse the document to get questions and image data
        val (questionDetails, imageHashToData) = parseDocument(filePath)

        // 没有解析到题目时不要把空试卷写进列表，直接让调用方提示用户检查模板格式。
        if (questionDetails.isEmpty()) {
            throw IllegalStateException(
                "没有解析到题目，请检查文档是否符合模板格式（&&填空 / &&选项 / &&答案 ...）"
            )
        }
        
        // Save all data after parsing is complete
        // 1. Save cached images with proper path structure
        imageHashToData.forEach { (imageHash, bytes) ->
            ParserContext.saveImage(imageHash, bytes)
        }
        
        // 2. Save PaperInfo to database
        DataRepository.insertPaperWithHash(
            title = file.nameWithoutExtension,
            path = filePath,
            hash = fileHash,
            questionCount = questionDetails.size
        )
        
        // 3. Save questions to JSON file
        saveQuestionsToCache(questionDetails)
        return questionDetails.size
    }

    /**
     * Parse a document file and return questions with image data.
     * This is a pure parsing method that doesn't perform any save operations.
     * 
     * @param filePath The absolute path to the document file
     * @return Pair of (questions list, image hash to data map)
     */
    private fun parseDocument(filePath: String): Pair<List<QuestionDetail>, Map<String, ByteArray>> {
        if (filePath.endsWith(".txt", ignoreCase = true)) {
            return parseTextDocument(filePath)
        }
        if (filePath.endsWith(".xls", ignoreCase = true) || filePath.endsWith(".xlsx", ignoreCase = true)) {
            return parseExcelDocument(filePath)
        }
        val imageHashToData = mutableMapOf<String, ByteArray>()
        val questionDetails = mutableListOf<QuestionDetail>()
        
        try {
            FileInputStream(File(filePath)).use { inputStream ->
                val document = XWPFDocument(inputStream)
                val splitTitleSeparatorResult = splitByTitleSeparator(document.paragraphs)
                splitTitleSeparatorResult.forEach { questionParas ->
                    val questionUnits = splitBySeparator(questionParas)
                    val question = parseParagraphToQuestion(questionUnits, imageHashToData)
                    question?.let {
                        questionDetails.add(question)
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            throw RuntimeException("Failed to parse file: ${e.message}", e)
        }
        
        return Pair(questionDetails, imageHashToData)
    }

    /**
     * Save questions list to JSON file in cache directory
     */
    private fun saveQuestionsToCache(questions: List<QuestionDetail>) {
        try {
            val gson = Gson()
            ParserContext.saveQuestions(gson.toJson(questions))
        } catch (e: Exception) {
            e.printStackTrace()
            throw RuntimeException("Failed to save questions to cache: ${e.message}", e)
        }
    }

    // 以`&&填空 &&判断等`为分界
    private fun splitByTitleSeparator(paras: List<XWPFParagraph>): List<List<XWPFParagraph>> {
        val result = mutableListOf<List<XWPFParagraph>>()
        var curParas = mutableListOf<XWPFParagraph>()
        for (i in paras.indices) {
            val curItem = paras[i]
            if (curItem.isEmpty || curItem.runs.isEmpty()) {
                continue
            }
            if (ParserConstants.isQuestionSeparator(curItem.text)) {
                if (curParas.isNotEmpty()) {
                    result.add(curParas)
                    curParas = mutableListOf()
                }
            }
            curParas.add(curItem)
        }
        if (curParas.isNotEmpty()) {
            result.add(curParas)
        }
        return result
    }

    private fun parseParagraphToQuestion(
        paras: List<List<XWPFParagraph>>,
        imageHashToData: MutableMap<String, ByteArray>
    ): QuestionDetail? {
        var body = listOf<Element>()
        val options = mutableListOf<OptionItems>()
        var rawAnswer = listOf<Element>()
        var type = QuestionType.ERROR_TYPE
        
        paras.forEach {
            if (it.isNotEmpty()) {
                val text = it[0].text
                when {
                    ParserConstants.isQuestionSeparator(text) -> {
                        type = parseType(it)
                        body = parseParagraphToElement(it, imageHashToData)
                    }
                    ParserConstants.isOption(text) -> {
                        options.add(OptionItems(parseParagraphToElement(it, imageHashToData)))
                    }
                    ParserConstants.isAnswer(text) -> {
                        rawAnswer = parseParagraphToElement(it, imageHashToData)
                    }
                }
            }
        }

        val answer = when (type) {
            QuestionType.TRUE_FALSE -> {
                Answer(
                    tfAnswer = ParserConstants.toTrueFalseAnswer(rawAnswer.firstOrNull()?.content ?: "")
                )
            }
            QuestionType.MULTIPLE_CHOICE,
            QuestionType.SINGLE_CHOICE -> {
                Answer(
                    optionAnswer = if (rawAnswer.isNotEmpty()) {
                        rawAnswer[0].content.lowercase().trim().toCharArray().map {
                            it - 'a'
                        }.toList()
                    } else {
                        emptyList()
                    }
                )
            }
            else -> {
                Answer(
                    commonAnswer = rawAnswer
                )
            }
        }
        
        return if (type != QuestionType.ERROR_TYPE) {
            QuestionDetail(
                type = type,
                body = body,
                options = options,
                answer = answer
            )
        } else {
            null
        }
    }

    // 以`&&`为分界
    private fun splitBySeparator(paras: List<XWPFParagraph>): List<List<XWPFParagraph>> {
        val result = mutableListOf<List<XWPFParagraph>>()
        var curParas = mutableListOf<XWPFParagraph>()
        for (item in paras) {
            if (item.isEmpty || item.runs.isEmpty()) {
                continue
            }
            if (item.text.isNotEmpty() && item.text.startsWith(ParserConstants.SEPARATOR)) {
                if (curParas.isNotEmpty()) {
                    result.add(curParas)
                    curParas = mutableListOf()
                }
            }
            curParas.add(item)
        }
        if (curParas.isNotEmpty()) {
            result.add(curParas)
        }
        return result
    }

    private fun parseType(paras: List<XWPFParagraph>): Int {
        if (paras.isEmpty()) {
            return QuestionType.ERROR_TYPE
        }
        val typeText = paras[0].text
        return ParserConstants.getQuestionType(typeText)
    }

    private fun parseParagraphToElement(
        paras: List<XWPFParagraph>,
        imageHashToData: MutableMap<String, ByteArray>
    ): List<Element> {
        val result = mutableListOf<Element>()
        paras.filter {
            !it.text.startsWith(ParserConstants.SEPARATOR)
        }.forEach {
            val builder = StringBuilder()
            it.runs.forEachIndexed{ index, run ->
                if (run.text().isNotEmpty()) {
                    builder.append(run.text())
                }
                if (run.embeddedPictures.isNotEmpty()) {
                    if (builder.toString().isNotEmpty()) {
                        val element = Element(Element.TEXT, builder.toString())
                        result.add(element)
                        builder.clear()
                    }
                    run.embeddedPictures.forEach { picture ->
                        val imageHash = FileUtils.generateHash(picture.pictureData.data)
                        imageHashToData[imageHash] = picture.pictureData.data
                        // Store just the hash in content, path will be constructed when saving
                        val element = Element(Element.PICTURE, imageHash)
                        result.add(element)
                    }
                }
                if (index == it.runs.size - 1 && builder.toString().isNotEmpty()) {
                    val element = Element(Element.TEXT, builder.toString())
                    result.add(element)
                }
            }
        }
        return result
    }

    private fun parseTextDocument(filePath: String): Pair<List<QuestionDetail>, Map<String, ByteArray>> {
        val questionDetails = mutableListOf<QuestionDetail>()
        val lines = File(filePath).readLines()
        val splitTitleSeparatorResult = splitLinesByTitleSeparator(lines)
        splitTitleSeparatorResult.forEach { questionLines ->
            val questionUnits = splitLinesBySeparator(questionLines)
            val question = parseLinesToQuestion(questionUnits)
            question?.let {
                questionDetails.add(it)
            }
        }
        return Pair(questionDetails, emptyMap())
    }

    private fun parseExcelDocument(filePath: String): Pair<List<QuestionDetail>, Map<String, ByteArray>> {
        val questionDetails = mutableListOf<QuestionDetail>()
        val text = ExcelTextExtractor.extractText(filePath)
        val lines = text.lines()
        val splitTitleSeparatorResult = splitLinesByTitleSeparator(lines)
        splitTitleSeparatorResult.forEach { questionLines ->
            val questionUnits = splitLinesBySeparator(questionLines)
            val question = parseLinesToQuestion(questionUnits)
            question?.let {
                questionDetails.add(it)
            }
        }
        return Pair(questionDetails, emptyMap())
    }

    private fun splitLinesByTitleSeparator(lines: List<String>): List<List<String>> {
        val result = mutableListOf<List<String>>()
        var curLines = mutableListOf<String>()
        for (line in lines) {
            if (line.isBlank()) continue
            if (ParserConstants.isQuestionSeparator(line)) {
                if (curLines.isNotEmpty()) {
                    result.add(curLines)
                    curLines = mutableListOf()
                }
            }
            curLines.add(line)
        }
        if (curLines.isNotEmpty()) {
            result.add(curLines)
        }
        return result
    }

    private fun splitLinesBySeparator(lines: List<String>): List<List<String>> {
        val result = mutableListOf<List<String>>()
        var curLines = mutableListOf<String>()
        for (line in lines) {
            if (line.isBlank()) continue
            if (line.startsWith(ParserConstants.SEPARATOR)) {
                if (curLines.isNotEmpty()) {
                    result.add(curLines)
                    curLines = mutableListOf()
                }
            }
            curLines.add(line)
        }
        if (curLines.isNotEmpty()) {
            result.add(curLines)
        }
        return result
    }

    private fun parseLinesToQuestion(units: List<List<String>>): QuestionDetail? {
        var body = listOf<Element>()
        val options = mutableListOf<OptionItems>()
        var rawAnswer = listOf<Element>()
        var type = QuestionType.ERROR_TYPE

        units.forEach { unit ->
            if (unit.isNotEmpty()) {
                val text = unit[0]
                when {
                    ParserConstants.isQuestionSeparator(text) -> {
                        type = parseTypeFromLines(unit)
                        body = parseLinesToElement(unit)
                    }
                    ParserConstants.isOption(text) -> {
                        options.add(OptionItems(parseLinesToElement(unit)))
                    }
                    ParserConstants.isAnswer(text) -> {
                        rawAnswer = parseLinesToElement(unit)
                    }
                }
            }
        }

        val answer = when (type) {
            QuestionType.TRUE_FALSE -> {
                Answer(
                    tfAnswer = ParserConstants.toTrueFalseAnswer(rawAnswer.firstOrNull()?.content ?: "")
                )
            }
            QuestionType.MULTIPLE_CHOICE,
            QuestionType.SINGLE_CHOICE -> {
                Answer(
                    optionAnswer = if (rawAnswer.isNotEmpty()) {
                        rawAnswer[0].content.lowercase().trim().toCharArray().map {
                            it - 'a'
                        }.toList()
                    } else {
                        emptyList()
                    }
                )
            }
            else -> {
                Answer(
                    commonAnswer = rawAnswer
                )
            }
        }

        return if (type != QuestionType.ERROR_TYPE) {
            QuestionDetail(
                type = type,
                body = body,
                options = options,
                answer = answer
            )
        } else {
            null
        }
    }

    private fun parseTypeFromLines(lines: List<String>): Int {
        if (lines.isEmpty()) {
            return QuestionType.ERROR_TYPE
        }
        val typeText = lines[0]
        return ParserConstants.getQuestionType(typeText)
    }

    private fun parseLinesToElement(lines: List<String>): List<Element> {
        val result = mutableListOf<Element>()
        lines.filter {
            !it.startsWith(ParserConstants.SEPARATOR)
        }.forEach { line ->
            if (line.isNotBlank()) {
                result.add(Element(Element.TEXT, line))
            }
        }
        return result
    }
}

object ParserContext {
    private const val PARSED_IMAGE_FOLDER = "image"
    private const val PARSED_QUESTIONS_JSON_FILE = "questions.json"

    private var paperHash: String = ""

    fun prepare(paperHash: String) {
        require(paperHash.isNotBlank()) { "paperHash must not be blank" }
        val cachePaperFolder = File(ContextHolder.application.filesDir, paperHash)
        if (!cachePaperFolder.exists()) {
            cachePaperFolder.mkdirs()
        } else {
            cachePaperFolder.deleteRecursively()
            cachePaperFolder.mkdirs()
        }
        this.paperHash = paperHash
    }

    private fun getImageFile(relativePath: String): File {
        val cacheParentFolder = File(ContextHolder.application.filesDir, paperHash)
        return File(cacheParentFolder, relativePath)
    }

    fun saveImage(hash: String, data: ByteArray) {
        val imageFolder = File(ContextHolder.application.filesDir, "$paperHash/$PARSED_IMAGE_FOLDER")
        if (!imageFolder.exists()) {
            imageFolder.mkdirs()
        }
        val imageFile = File(ContextHolder.application.filesDir, "$paperHash/$PARSED_IMAGE_FOLDER/$hash")
        try {
            FileOutputStream(imageFile).use { it.write(data) }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun saveQuestions(data: String) {
        val jsonFile = File(ContextHolder.application.filesDir, "$paperHash/$PARSED_QUESTIONS_JSON_FILE")
        try {
            FileOutputStream(jsonFile).use { it.write(data.toByteArray()) }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun delete(relativePath: String) {
        val file = getImageFile(relativePath)
        if (file.exists()) {
            file.delete()
        }
    }
}
