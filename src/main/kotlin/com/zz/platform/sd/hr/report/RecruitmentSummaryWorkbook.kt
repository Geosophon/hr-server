package com.zz.platform.sd.hr.report

import org.apache.poi.ss.SpreadsheetVersion
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.ss.usermodel.VerticalAlignment
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.streaming.SXSSFWorkbook
import java.io.OutputStream
import java.time.LocalDate
import java.time.OffsetDateTime

internal object RecruitmentSummaryWorkbook {
    fun write(output: OutputStream, load: (Long, Int) -> List<Map<String, Any?>>): Long {
        val book = SXSSFWorkbook(100)
        try {
            val header = book.createCellStyle().apply {
                fillForegroundColor = IndexedColors.DARK_BLUE.index
                fillPattern = org.apache.poi.ss.usermodel.FillPatternType.SOLID_FOREGROUND
                alignment = HorizontalAlignment.CENTER
                verticalAlignment = VerticalAlignment.CENTER
                setFont(book.createFont().apply { bold = true; color = IndexedColors.WHITE.index })
            }
            val date = book.createCellStyle().apply { dataFormat = book.createDataFormat().getFormat("yyyy-mm-dd") }
            val dateTime = book.createCellStyle().apply { dataFormat = book.createDataFormat().getFormat("yyyy-mm-dd hh:mm") }
            fun sheet(index: Int) = book.createSheet(if (index == 1) "招聘信息汇总表" else "招聘信息汇总表 ($index)").apply {
                createFreezePane(3, 2)
                val groups = createRow(0).apply { heightInPoints = 24f }
                val titles = createRow(1).apply { heightInPoints = 22f }
                for ((index, column) in RecruitmentSummary.columns.withIndex()) {
                    setColumnWidth(index, column.width * 37)
                    groups.createCell(index).apply { cellStyle = header; setCellValue(column.group ?: column.title) }
                    titles.createCell(index).apply { cellStyle = header; if (column.group != null) setCellValue(column.title) }
                    if (column.group == null) addMergedRegion(CellRangeAddress(0, 1, index, index))
                }
                RecruitmentSummary.columns.withIndex().filter { it.value.group != null }.groupBy { it.value.group }.values.forEach { cells ->
                    addMergedRegion(CellRangeAddress(0, 0, cells.first().index, cells.last().index))
                }
            }
            var sheetIndex = 1
            var current = sheet(sheetIndex)
            var nextRow = 2
            var count = 0L
            val batchSize = 1000
            do {
                val batch = load(count, batchSize)
                for (item in batch) {
                    if (nextRow == SpreadsheetVersion.EXCEL2007.maxRows) {
                        current = sheet(++sheetIndex)
                        nextRow = 2
                    }
                    val row = current.createRow(nextRow++)
                    val values = RecruitmentSummary.display(item, ++count)
                    for ((index, column) in RecruitmentSummary.columns.withIndex()) {
                        val value = values[column.field] ?: continue
                        val cell = row.createCell(index)
                        when {
                            value is Number -> cell.setCellValue(value.toDouble())
                            column.field == "expectedStartDate" -> { cell.setCellValue(LocalDate.parse(value.toString()).atStartOfDay()); cell.cellStyle = date }
                            column.field == "interviewTime" -> {
                                cell.setCellValue(OffsetDateTime.parse(value.toString()).atZoneSameInstant(RecruitmentSummary.zone).toLocalDateTime())
                                cell.cellStyle = dateTime
                            }
                            else -> cell.setCellValue(value.toString().take(SpreadsheetVersion.EXCEL2007.maxTextLength))
                        }
                    }
                }
            } while (batch.size == batchSize)
            book.write(output)
            return count
        } finally {
            try { book.close() } finally { book.dispose() }
        }
    }
}
