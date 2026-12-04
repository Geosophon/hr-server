package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.report.RecruitmentSummary
import com.zz.platform.sd.hr.report.RecruitmentSummaryQuery
import com.zz.platform.sd.hr.report.RecruitmentSummaryWorkbook
import org.anyline.dao.init.DefaultDao
import org.anyline.data.jdbc.adapter.init.DefaultJDBCActuator
import org.anyline.data.jdbc.postgresql.PostgresqlAdapter
import org.anyline.data.jdbc.runtime.JDBCRuntime
import org.anyline.service.init.DefaultService
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import org.noear.solon.SolonApp
import org.noear.solon.core.util.MultiMap
import org.postgresql.ds.PGSimpleDataSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@EnabledIfSystemProperty(named = "hr.report.test.port", matches = "[0-9]+")
class RecruitmentSummaryDatabaseTest {
    private class BareApp : SolonApp(RecruitmentSummaryDatabaseTest::class.java, MultiMap<String>())
    private class Runtime : Solon() { companion object { fun install(app: SolonApp?) = appSet(app) } }

    @Test fun `real PostgreSQL query applies report scope filters and stable pagination`() {
        val source = PGSimpleDataSource().apply {
            serverNames = arrayOf("127.0.0.1")
            portNumbers = intArrayOf(System.getProperty("hr.report.test.port").toInt())
            databaseName = "postgres"
            user = "postgres"
        }
        val schema = "hr_report_" + UUID.randomUUID().toString().replace("-", "")
        source.connection.use { connection ->
            connection.createStatement().use { it.execute("create schema $schema") }
        }
        source.currentSchema = schema
        val previous = Solon.app()
        val app = BareApp().apply { cfg().put("hr.recruitment.tenant-id", "zz") }
        Runtime.install(app)
        try {
            source.connection.use { connection ->
                connection.createStatement().use { statement -> statement.execute(fixture) }
            }
            val adapter = PostgresqlAdapter().apply { actuator = DefaultJDBCActuator() }
            val db = DefaultService<Any>().setDao(DefaultDao<Any>().apply { setRuntime(JDBCRuntime(schema, source, adapter)) })
            fun query(params: Map<String, Any?> = emptyMap()) = RecruitmentSummaryQuery(db, RecruitmentSummary.filter(params))
            val all = query()
            val rows = all.rows(0, 20, includeTotal = true)
            assertEquals(6L, all.count())
            assertEquals("6", rows.first()["matchedCount"].toString())
            assertEquals(listOf("106:null", "102:null", "101:230", "101:231", "100:220", "100:221"), rows.map { "${it["applicationRecordId"]}:${it["appointmentId"]}" })
            val firstApp = rows.filter { it["applicationRecordId"] == "100" }
            assertTrue(firstApp.all { it["contactName"] == "实际收录人" && it["screenScore"].toString() == "0" })
            assertEquals("面试官甲、面试官乙", firstApp.first()["interviewers"])
            assertEquals("无收录时的首发HR", rows.first { it["appointmentId"] == "231" }["contactName"])
            assertNull(rows.first { it["applicationRecordId"] == "102" }["contactName"])
            assertEquals(listOf(null, null, "招聘邮箱", "招聘邮箱", "校园双选会", "校园双选会"), rows.map { it["sourceDescription"] })
            assertEquals("2026-12-10", firstApp.first()["expectedStartDate"])
            assertTrue(firstApp.first()["interviewTime"].toString().endsWith("Z"))

            val interviewFilter = query(mapOf(
                "candidateName" to "一候选", "jobId" to listOf("9", "10"), "school" to "院校%_", "major" to "计算",
                "interviewerId" to "31", "interviewResult" to "pass", "education" to "master",
            ))
            assertEquals(listOf("220"), interviewFilter.rows(0, 20).map { it["appointmentId"] })
            assertEquals(3L, query(mapOf("school" to "学院", "major" to "数学")).count())
            assertEquals(0L, query(mapOf("candidateName" to "研发")).count())
            assertEquals(0L, query(mapOf("school" to "计算机")).count())
            assertEquals(0L, query(mapOf("major" to "院校%_")).count())
            assertEquals(0L, query(mapOf("school" to "院校__")).count())
            assertTrue(query(mapOf("keyword" to "院校__")).rows(0, 20).isEmpty())
            val dateFilter = mapOf("appliedDateRange" to listOf("2026-11-27", "2026-11-27"), "sourceType" to "offline", "offerState" to "accepted")
            assertEquals(listOf("220", "221"), query(dateFilter).rows(0, 20).map { it["appointmentId"] })

            val multiSelect = mapOf(
                "jobId" to listOf("9", "10"), "sourceType" to listOf("offline", "email"),
                "stage" to listOf("offer_accepted", "interview_passed"),
                "interviewerId" to listOf("32", "33"), "education" to listOf("bachelor", "master"),
                "interviewResult" to listOf("pass", "pending"), "offerState" to listOf("accepted", "none"),
            )
            assertEquals(listOf("220"), query(multiSelect).rows(0, 20).map { it["appointmentId"] })
            val byJobThenTime = query(multiSelect - setOf("education", "interviewerId") + ("sorts" to listOf(
                mapOf("field" to "jobTitle", "direction" to "asc"),
                mapOf("field" to "interviewTime", "direction" to "desc"),
            )))
            val ranked = byJobThenTime.rows(0, 20)
            assertEquals(setOf(listOf("221", "220"), listOf("231", "230")),
                ranked.chunked(2).map { batch -> batch.map { it["appointmentId"] } }.toSet())

            val sorted = query(mapOf("sorts" to listOf(mapOf("field" to "interviewScore", "direction" to "asc"))))
            val whole = sorted.rows(0, 20)
            assertEquals(listOf("230", "220"), whole.take(2).map { it["appointmentId"] })
            assertEquals(whole, (0L..4L step 2).flatMap { sorted.rows(it, 2) })
            val workbookBytes = ByteArrayOutputStream()
            assertEquals(6L, RecruitmentSummaryWorkbook.write(workbookBytes) { offset, size -> sorted.rows(offset, size) })
            XSSFWorkbook(ByteArrayInputStream(workbookBytes.toByteArray())).use { workbook ->
                val sheet = workbook.getSheetAt(0)
                assertEquals(whole.map { it["candidateName"] }, (2..7).map { sheet.getRow(it).getCell(1).stringCellValue })
                assertEquals(90.0, sheet.getRow(2).getCell(18).numericCellValue)
                assertEquals(95.0, sheet.getRow(3).getCell(18).numericCellValue)
            }
            assertEquals("实际收录人", RecruitmentSummaryQuery(db, RecruitmentSummary.filter(mapOf("jobId" to "9")), false).rows(0, 20).first()["contactName"])
            val config = all.config()
            assertEquals(22, (config["columns"] as List<*>).size)
            val filters = (config["filters"] as List<*>).map { it as Map<*, *> }
            val filterFields = filters.map { it["field"] }
            assertEquals(listOf("candidateName", "jobId", "school", "major"), filterFields.take(4))
            assertTrue("keyword" !in filterFields)
            assertEquals(listOf("sourceDescription", "sourceType"), filterFields.subList(4, 6))
            val sources = filters.single { it["field"] == "sourceDescription" }
            assertEquals("select", sources["kind"])
            assertEquals(setOf("校园双选会", "招聘邮箱"), (sources["options"] as List<*>).map { (it as Map<*, *>)["value"] }.toSet())
            val sourceFilter = mapOf("sourceDescription" to listOf("校园双选会", "招聘邮箱"))
            assertEquals(4L, query(sourceFilter).count())
            val emailSource = query(sourceFilter + ("sourceType" to "email"))
            assertEquals(listOf("230", "231"), emailSource.rows(0, 20).map { it["appointmentId"] })
            assertEquals(0L, query(mapOf("sourceDescription" to "双选会")).count())
            val sourceWorkbook = ByteArrayOutputStream()
            assertEquals(2L, RecruitmentSummaryWorkbook.write(sourceWorkbook) { offset, size -> emailSource.rows(offset, size) })
            XSSFWorkbook(ByteArrayInputStream(sourceWorkbook.toByteArray())).use { workbook ->
                val sheet = workbook.getSheetAt(0)
                assertEquals(listOf("招聘邮箱", "招聘邮箱"), (2..3).map { sheet.getRow(it).getCell(3).stringCellValue })
            }
            val contacts = filters.single { it["field"] == "contactName" }
            assertEquals("select", contacts["kind"])
            assertEquals(
                setOf("实际收录人", "无收录时的首发HR"),
                (contacts["options"] as List<*>).map { (it as Map<*, *>)["value"] }.toSet(),
            )
            assertEquals(listOf("220", "221"), query(mapOf("contactName" to listOf("实际收录人"))).rows(0, 20).map { it["appointmentId"] })
            assertEquals(listOf("230", "231"), query(mapOf("contactName" to listOf("无收录时的首发HR"))).rows(0, 20).map { it["appointmentId"] })
            assertEquals(4L, query(mapOf("contactName" to listOf("实际收录人", "无收录时的首发HR"))).count())

            val sortOptions = (config["sortOptions"] as List<*>).map { it as Map<*, *> }
            val columns = RecruitmentSummary.columns.filter { it.field != "number" }
            assertEquals(columns.map { it.field } + "appliedTime", sortOptions.map { it["value"] })
            assertEquals(columns.map { it.group.orEmpty() + it.title } + "投递时间", sortOptions.map { it["label"] })
            for (option in sortOptions) {
                val criteria = mapOf("sorts" to listOf(mapOf("field" to option["value"], "direction" to "asc")))
                assertEquals(6, query(criteria).rows(0, 20).size, option["label"].toString())
            }
            val byAppliedTime = query(mapOf("sorts" to listOf(mapOf("field" to "appliedTime", "direction" to "asc"))))
            assertEquals(listOf("100", "100", "106", "102", "101", "101"), byAppliedTime.rows(0, 20).map { it["applicationRecordId"] })
            val bySchoolThenScore = query(mapOf(
                "jobId" to listOf("9", "11", "12"),
                "sorts" to listOf(
                    mapOf("field" to "bachelorSchool", "direction" to "asc"),
                    mapOf("field" to "interviewScore", "direction" to "desc"),
                ),
            )).rows(0, 20)
            assertEquals(listOf("220", null, "221", null), bySchoolThenScore.map { it["appointmentId"] })
            assertEquals(listOf("100", "106", "100", "102"), bySchoolThenScore.map { it["applicationRecordId"] })
            assertEquals(listOf("院校%_", "院校%_", "院校%_", null),
                bySchoolThenScore.mapIndexed { index, row -> RecruitmentSummary.display(row, index.toLong() + 1)["bachelorSchool"] })
        } finally {
            Runtime.install(previous)
            source.connection.use { connection ->
                connection.createStatement().use { it.execute("drop schema $schema cascade") }
            }
        }
    }

    private val fixture = """
        create table hr_application (id bigint, tenant_id text, application_id text, job_id bigint, candidate_id bigint, resume_version_id bigint, state text,
            current_round_no int, found_time timestamp, update_time timestamp, snapshot jsonb, latest_interview_result_id bigint, archived boolean);
        create table hr_candidate (id bigint, tenant_id text, application_id text, name text);
        create table hr_resume_version (id bigint, tenant_id text, application_id text, gender text, education_level text, school text, major text, profile jsonb, education_history jsonb);
        create table hr_application_event (id bigint, tenant_id text, application_id text, application_record_id bigint, event_type text, found_time timestamp, payload jsonb);
        create table hr_ai_execution (id bigint, tenant_id text, application_id text, application_record_id bigint, kind text, found_time timestamp, state text, report jsonb);
        create table hr_offline_resume (id bigint, tenant_id text, application_id text, founder bigint, founder_name text, application_record_id bigint, found_time timestamp, archived boolean, source text);
        create table hr_appointment (id bigint, tenant_id text, application_id text, application_record_id bigint, start_at timestamp, state text);
        create table hr_meeting_arrangement_send (id bigint, tenant_id text, application_id text, appointment_id bigint, founder bigint, founder_name text, actor_type text, confirmed_at timestamp, snapshot jsonb);
        create table hr_appointment_participant (id bigint, tenant_id text, application_id text, appointment_id bigint, participant_id bigint, kind text, assignment_state text, confirmed boolean);
        create table hr_interviewer (tenant_id text, application_id text, employee_id bigint, employee_name text);
        create table hr_interview_result (id bigint, tenant_id text, application_id text, application_record_id bigint, appointment_id bigint, score numeric, conclusion text);
        create table hr_offer (id bigint, tenant_id text, application_id text, application_record_id bigint, state text, current_version_id bigint);
        create table hr_offer_version (id bigint, tenant_id text, application_id text, offer_id bigint, snapshot jsonb);
        insert into hr_candidate values (1,'zz','hr','同一候选人'),(2,'zz','hr','测试乙'),(3,'zz','hr','测试丙'),(2,'other','hr','其他租户');
        insert into hr_resume_version values (11,'zz','hr','女','硕士','学院','数学','{}','[{"degree":"本科","school":"院校%_","major":"计算机"}]');
        insert into hr_application values
          (100,'zz','hr',9,1,11,'offer_accepted',2,'2026-11-26 16:00','2026-11-28','{"sourceDescription":" 校园双选会 ","sourceType":"offline","offlineResumeId":"20","job":{"title":"研发"}}',301,false),
          (101,'zz','hr',10,2,null,'interview_passed',2,'2026-11-27 16:00','2026-11-28','{"sourceType":"email","job":{"title":"销售"}}',302,false),
          (102,'zz','hr',11,3,null,'screening_pending',1,'2026-11-27','2026-11-28','{"job":{"title":"设计"}}',null,false),
          (103,'zz','hr',11,3,null,'closed',1,'2026-11-27','2026-11-28','{"sourceDescription":"已归档来源"}',null,true),
          (104,'other','hr',11,2,null,'closed',1,'2026-11-27','2026-11-28','{"sourceDescription":"其他租户来源"}',null,false),
          (105,'zz','hr',11,3,null,'resume_manual',1,'2026-11-27','2026-11-28','{"offlineReviewPending":true,"sourceDescription":"待核对来源"}',null,false),
          (106,'zz','hr',12,1,11,'screening_pending',1,'2026-11-27','2026-11-28','{"sourceDescription":" ","job":{"title":"产品"}}',null,false);
        insert into hr_offline_resume values
          (20,'zz','hr',10,'实际收录人',100,'2026-11-23',false,'旧校园来源'),
          (21,'zz','hr',0,'后台任务',101,'2026-11-23',false,' 招聘邮箱 '),
          (22,'zz','hr',10,'已归档收录人',102,'2026-11-23',true,'已归档收录来源');
        insert into hr_appointment values
          (110,'zz','hr',100,'2026-11-25','completed'),(218,'zz','hr',100,'2026-11-26','replaced'),
          (220,'zz','hr',100,'2026-11-27 00:30','completed'),(221,'zz','hr',100,'2026-11-29','confirmed'),
          (230,'zz','hr',101,'2026-11-27 00:00','completed'),(231,'zz','hr',101,'2026-11-28','confirmed');
        insert into hr_meeting_arrangement_send values
          (500,'zz','hr',220,52,'有收录的发送HR','employee','2026-11-25','{}'),
          (501,'zz','hr',230,53,'无收录时的首发HR','employee','2026-11-26','{}'),
          (502,'zz','hr',231,54,'后续轮次HR','employee','2026-11-27','{}');
        insert into hr_interviewer values ('zz','hr',31,'面试官甲'),('zz','hr',32,'面试官乙'),('zz','hr',33,'已转交');
        insert into hr_appointment_participant values (26,'zz','hr',220,31,'employee','active',true),
          (27,'zz','hr',220,32,'employee','active',true),(28,'zz','hr',220,33,'employee','transferred',true);
        insert into hr_interview_result values (301,'zz','hr',100,220,95,'pass'),(302,'zz','hr',101,230,90,'pass');
        insert into hr_ai_execution values (307,'zz','hr',100,'screen','2026-11-26','succeeded','{"score":80}');
        insert into hr_application_event values (200,'zz','hr',100,'recommended_job_selected','2026-11-25','{}'),
          (208,'zz','hr',100,'screen_score_adjusted','2026-11-26','{"screenExecutionId":"307","score":0}');
        insert into hr_offer values (601,'zz','hr',100,'accepted',602);
        insert into hr_offer_version values (602,'zz','hr',601,'{"startDate":"2026-12-10"}');
    """.trimIndent()
}
