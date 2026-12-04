package com.zz.platform.sd.hr.report

import com.zz.platform.sd.auth.request.RequestAuthorizationCommand
import com.zz.platform.sd.auth.request.RequestAuthorizationService
import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context as DatasetContext
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.Body
import org.noear.solon.annotation.Component
import org.noear.solon.annotation.Controller
import org.noear.solon.annotation.Mapping
import org.noear.solon.annotation.Post
import org.noear.solon.core.handle.Context
import org.slf4j.LoggerFactory
import java.nio.file.Files

@Dataset(type = DatasetType.BEAN, applicationId = "hr", modelId = RecruitmentSummary.MENU, datasetIds = ["list"])
@Component
class RecruitmentSummaryDataset : BeanDataset() {
    fun list(context: DatasetContext): Any {
        if (context.zzUrl.menuId != RecruitmentSummary.MENU || context.zzUrl.buttonId != "search") {
            JobRules.fail("报表查询入口无效", 403)
        }
        HrAccess.requireEmployee(HrAccess.actor(context))
        val input = context.getParam(RecruitmentSummary.MENU, "list").orEmpty()
        JobRules.rejectUnknown(input, RecruitmentSummary.queryKeys)
        val page = JobRules.integer(input["page"] ?: 1, "页码", 1, Int.MAX_VALUE)
        val size = JobRules.integer(input["pageSize"] ?: 20, "每页条数", 1, 100)
        val offset = (page.toLong() - 1) * size
        val db = RecruitmentDb.db()
        val query = RecruitmentSummaryQuery(db, RecruitmentSummary.filter(input - setOf("page", "pageSize", "requireConfig")))
        val rows = query.rows(offset, size, includeTotal = true)
        val count = rows.firstOrNull()?.get("matchedCount")?.toString()?.toLong() ?: if (offset == 0L) 0L else query.count()
        val result = mapOf(
            "rows" to rows.mapIndexed { index, row -> RecruitmentSummary.display(row, offset + index + 1) },
            "total" to count, "page" to page, "pageSize" to size,
            "config" to if (input["requireConfig"] in setOf(true, 1)) query.config() else null,
        )
        return mapOf("data" to result)
    }
}

/** Binary responses use the same platform button authorization as Dataset requests. */
@Controller
class RecruitmentSummaryExportController(private val authorization: RequestAuthorizationService) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Post
    @Mapping("/recruitment-report/export")
    fun export(@Body input: Map<String, Any?>) {
        val ctx = Context.current()
        val session = authorization.authorize(RequestAuthorizationCommand(
            sessionId = ctx.header("sessionId").orEmpty(), applicationId = "hr", clientId = "qw",
            menuId = RecruitmentSummary.MENU, buttonId = "export", verifyPermission = true,
        )).session
        if (session.tenant?.tenantId != JobAccess.TENANT || session.application?.applicationId != "hr") {
            JobRules.fail("报表导出会话作用域无效", 403)
        }
        val actor = RecruitmentDb.Actor(session.user.id ?: JobRules.fail("会话无效", 401), session.user.name.orEmpty(), "employee")
        HrAccess.requireEmployee(actor)
        val filter = RecruitmentSummary.filter(input)
        val started = System.nanoTime()
        val file = Files.createTempFile("hr-recruitment-summary-", ".xlsx")
        try {
            val count = Files.newOutputStream(file).use { output ->
                RecruitmentDb.tx { db ->
                    // Pagination must see one snapshot for the entire workbook.
                    RecruitmentDb.execute(db, "set transaction isolation level repeatable read read only", emptyList())
                    val query = RecruitmentSummaryQuery(db, filter)
                    RecruitmentSummaryWorkbook.write(output) { offset, size -> query.rows(offset, size) }
                }
            }
            ctx.contentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
            ctx.headerSet("Content-Disposition", "attachment; filename=\"recruitment-summary.xlsx\"; filename*=UTF-8''%E6%8B%9B%E8%81%98%E4%BF%A1%E6%81%AF%E6%B1%87%E6%80%BB%E8%A1%A8.xlsx")
            ctx.headerSet("Cache-Control", "private, no-store")
            ctx.headerSet("X-Content-Type-Options", "nosniff")
            ctx.headerSet("Content-Length", Files.size(file).toString())
            ctx.rendered = true
            Files.copy(file, ctx.outputStream())
            log.info("recruitment.summary.export actor={} rows={} elapsedMs={}", actor.id, count, (System.nanoTime() - started) / 1_000_000)
        } catch (exception: Exception) {
            log.warn("recruitment.summary.export.failed actor={} failure={}", actor.id, exception.javaClass.simpleName)
            if (!ctx.rendered) throw exception
        } finally {
            Files.deleteIfExists(file)
        }
    }
}
