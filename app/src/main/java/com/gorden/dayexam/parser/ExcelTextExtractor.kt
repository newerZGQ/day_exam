package com.gorden.dayexam.parser

import android.util.Log
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.Sheet
import org.apache.poi.ss.usermodel.Workbook
import org.apache.poi.ss.usermodel.WorkbookFactory
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.io.File
import java.io.BufferedInputStream
import java.io.FileInputStream

object ExcelTextExtractor {
    private const val TAG = "ExcelTextExtractor"

    fun extractText(filePath: String): String {
        return extractQuestionBlocks(filePath).joinToString("\n\n")
    }

    /**
     * @param preserveColumns 为 true 时保留空单元格，让表格的列对得上（AI 解析用）。
     *        例如某行没有选项时，答案列不会左移；否则模型会把「答案」误当成「选项」。
     */
    fun extractQuestionBlocks(filePath: String, preserveColumns: Boolean = false): List<String> {
        val formatter = DataFormatter()
        val blocks = mutableListOf<String>()
        val file = File(filePath)
        openWorkbook(file).use { workbook ->
            for (sheetIndex in 0 until workbook.numberOfSheets) {
                val sheet = workbook.getSheetAt(sheetIndex)
                val sheetBlocks = extractQuestionBlocks(sheet, formatter, preserveColumns)
                blocks.addAll(sheetBlocks)
                Log.d(TAG, "sheet=${sheet.sheetName} questionBlocks=${sheetBlocks.size}")
            }
        }
        Log.d(TAG, "extract complete blocks=${blocks.size}")
        return blocks
    }

    private fun extractQuestionBlocks(
        sheet: Sheet,
        formatter: DataFormatter,
        preserveColumns: Boolean,
    ): List<String> {
        val blocks = mutableListOf<String>()
        val groupedRanges = groupRowsByFirstColumn(sheet)
        for (range in groupedRanges) {
            val lines = mutableListOf<String>()
            for (rowIndex in range.first..range.last) {
                val row = sheet.getRow(rowIndex) ?: continue
                val cells = mutableListOf<String>()
                val lastCellNum = row.lastCellNum.toInt()
                if (lastCellNum <= 0) {
                    continue
                }
                for (cellIndex in 0 until lastCellNum) {
                    val cell = row.getCell(cellIndex)
                    val value = cell?.let { formatter.formatCellValue(it).trim() }.orEmpty()
                    if (preserveColumns) {
                        cells.add(value)
                    } else if (value.isNotEmpty()) {
                        cells.add(value)
                    }
                }
                if (preserveColumns) {
                    // 去掉末尾的空列，但保留中间的空列
                    while (cells.isNotEmpty() && cells.last().isEmpty()) {
                        cells.removeAt(cells.size - 1)
                    }
                }
                if (cells.any { it.isNotEmpty() }) {
                    lines.add(cells.joinToString(" | "))
                }
            }
            if (lines.isNotEmpty()) {
                blocks.add(lines.joinToString("\n"))
            }
        }
        return blocks
    }

    private fun groupRowsByFirstColumn(sheet: Sheet): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        val mergedStarts = mutableMapOf<Int, Int>()
        val coveredRows = mutableSetOf<Int>()
        for (regionIndex in 0 until sheet.numMergedRegions) {
            val region = sheet.getMergedRegion(regionIndex)
            if (region.containsColumn(0)) {
                val span = region.lastRow - region.firstRow + 1
                mergedStarts[region.firstRow] = maxOf(mergedStarts[region.firstRow] ?: 1, span)
                for (rowIndex in region.firstRow + 1..region.lastRow) {
                    coveredRows.add(rowIndex)
                }
            }
        }

        var rowIndex = sheet.firstRowNum
        while (rowIndex <= sheet.lastRowNum) {
            if (coveredRows.contains(rowIndex)) {
                rowIndex++
                continue
            }
            val span = mergedStarts[rowIndex] ?: 1
            val endRow = minOf(sheet.lastRowNum, rowIndex + span - 1)
            ranges.add(rowIndex..endRow)
            rowIndex = endRow + 1
        }
        return ranges
    }

    private fun CellRangeAddress.containsColumn(columnIndex: Int): Boolean {
        return firstColumn <= columnIndex && lastColumn >= columnIndex
    }

    private fun openWorkbook(file: File): Workbook {
        val extension = file.extension.lowercase()
        return try {
            when (extension) {
                "xlsx" -> {
                    BufferedInputStream(FileInputStream(file)).use { inputStream ->
                        XSSFWorkbook(inputStream)
                    }
                }
                "xls" -> {
                    BufferedInputStream(FileInputStream(file)).use { inputStream ->
                        HSSFWorkbook(inputStream)
                    }
                }
                else -> {
                    BufferedInputStream(FileInputStream(file)).use { inputStream ->
                        WorkbookFactory.create(inputStream)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "openWorkbook failed extension=$extension", e)
            throw e
        }
    }
}
