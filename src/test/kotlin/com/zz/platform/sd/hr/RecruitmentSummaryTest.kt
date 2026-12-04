package com.zz.platform.sd.hr

import com.zz.platform.sd.auth.request.RequestAuthorizationService
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.report.RecruitmentSummary
import com.zz.platform.sd.hr.report.RecruitmentSummaryExportController
import com.zz.platform.sd.hr.report.RecruitmentSummaryWorkbook
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.DateUtil
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.noear.solon.core.handle.Context
import org.noear.solon.core.handle.ContextEmpty
import org.noear.solon.util.RunnableTx
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecruitmentSummaryTest {
    @Test fun `filters bind literal searches and use Beijing day boundaries`() {
        val filter = RecruitmentSummary.filter(mapOf(
            "school" to "院校 %_", "education" to "master", "interviewerId" to "123",
            "appliedDateRange" to listOf("2026-11-27", "2026-11-27"),
            "sorts" to listOf(mapOf("field" to "interviewScore", "direction" to "desc")),
        ))
        assertEquals(listOf("院校 %_", "院校 %_", "master", "硕士", "硕士研究生", 123L, "2026-11-26T16:00", "2026-11-27T16:00"), filter.values)
        assertFalse(filter.clauses.contains("院校"))
        assertEquals(filter.clauses.count { it == '?' }, filter.values.size)
        assertEquals("interview_score desc nulls last, updated_at desc, application_record_id desc, appointment_id asc nulls last", filter.order)
        assertFailsWith<ZZException> { RecruitmentSummary.filter(mapOf("sorts" to List(2) { mapOf("field" to "interviewScore", "direction" to "asc") })) }
        assertFailsWith<ZZException> { RecruitmentSummary.filter(mapOf("sorts" to listOf(mapOf("field" to "unsupported", "direction" to "asc")))) }
        assertFailsWith<ZZException> { RecruitmentSummary.filter(mapOf("interviewDateRange" to listOf("2026-11-28", "2026-11-27"))) }
    }

    @Test fun `multiple filter selections match any value and combine across fields`() {
        val filter = RecruitmentSummary.filter(mapOf(
            "jobId" to listOf("12", "34", "12"),
            "sourceDescription" to listOf("校园双选会", "招聘邮箱", "校园双选会", ""),
            "sourceType" to listOf("offline", "email"),
            "interviewerId" to listOf("56", "78"),
            "offerState" to emptyList<String>(),
            "sorts" to listOf(
                mapOf("field" to "jobTitle", "direction" to "asc"),
                mapOf("field" to "interviewScore", "direction" to "desc"),
                mapOf("field" to "interviewTime", "direction" to "asc"),
            ),
        ))
        assertEquals("job_id in (?, ?) and source_description in (?, ?) and source_type in (?, ?) and interviewer_ids && array[?, ?]::bigint[]", filter.clauses)
        assertEquals(listOf(12L, 34L, "校园双选会", "招聘邮箱", "offline", "email", 56L, 78L), filter.values)
        assertTrue(filter.order.startsWith("job_title asc nulls last, interview_score desc nulls last, interview_time asc nulls last, "))
        assertFailsWith<ZZException> { RecruitmentSummary.filter(mapOf("sourceType" to listOf("offline", "unknown"))) }
        assertFailsWith<ZZException> { RecruitmentSummary.filter(mapOf("sourceDescription" to listOf(123))) }
        assertFailsWith<ZZException> { RecruitmentSummary.filter(mapOf("sourceDescription" to "校".repeat(201))) }
    }

    @Test fun `workbook contains one position column and typed data with grouped education`() {
        val rows = listOf(mapOf(
            "applicationRecordId" to "123", "appointmentId" to "456", "candidateName" to "=1+1", "jobTitle" to "工程师",
            "sourceDescription" to "校园双选会", "sourceType" to "offline",
            "education" to "硕士", "educationHistory" to """[{"degree":"本科","major":"物理","school":"某大学"}]""",
            "screenScore" to 0, "interviewScore" to 98.5, "interviewTime" to "2026-11-27T00:00:00Z", "expectedStartDate" to "2026-12-10",
        ))
        val bytes = ByteArrayOutputStream()
        assertEquals(1L, RecruitmentSummaryWorkbook.write(bytes) { offset, _ -> if (offset == 0L) rows else emptyList() })
        XSSFWorkbook(ByteArrayInputStream(bytes.toByteArray())).use { workbook ->
            val sheet = workbook.getSheetAt(0)
            assertEquals(listOf("职位"), sheet.getRow(0).filter { it.stringCellValue in setOf("职位", "岗位", "录用岗位") }.map { it.stringCellValue })
            assertEquals("来源", sheet.getRow(0).getCell(3).stringCellValue)
            assertEquals("招聘渠道", sheet.getRow(0).getCell(4).stringCellValue)
            assertTrue(sheet.mergedRegions.any { it.firstRow == 0 && it.firstColumn == 8 && it.lastColumn == 9 })
            assertEquals("本科", sheet.getRow(0).getCell(8).stringCellValue)
            assertEquals("院校", sheet.getRow(1).getCell(9).stringCellValue)
            val row = sheet.getRow(2)
            assertEquals(CellType.STRING, row.getCell(1).cellType)
            assertEquals("=1+1", row.getCell(1).stringCellValue)
            assertEquals("校园双选会", row.getCell(3).stringCellValue)
            assertEquals("线下收录", row.getCell(4).stringCellValue)
            assertEquals("物理", row.getCell(8).stringCellValue)
            assertEquals("某大学", row.getCell(9).stringCellValue)
            assertEquals(0.0, row.getCell(14).numericCellValue)
            assertEquals(98.5, row.getCell(18).numericCellValue)
            assertTrue(DateUtil.isCellDateFormatted(row.getCell(17)))
            assertEquals(LocalDateTime.parse("2026-11-27T08:00:00"), row.getCell(17).localDateTimeCellValue)
            assertEquals(LocalDateTime.parse("2026-12-10T00:00:00"), row.getCell(21).localDateTimeCellValue)
        }
    }

    @Test fun `download uses the report export grant before reading business data`() {
        val endpoint = RecruitmentSummaryExportController(RequestAuthorizationService { command ->
            assertEquals("hr", command.applicationId)
            assertEquals("qw", command.clientId)
            assertEquals("recruitmentSummary", command.menuId)
            assertEquals("export", command.buttonId)
            assertTrue(command.verifyPermission)
            throw ZZException(code = 403, message = "拒绝测试导出")
        })
        Context.currentWith(ContextEmpty(), RunnableTx<RuntimeException> {
            assertEquals(403, assertFailsWith<ZZException> { endpoint.export(emptyMap()) }.code)
        })
    }
}
