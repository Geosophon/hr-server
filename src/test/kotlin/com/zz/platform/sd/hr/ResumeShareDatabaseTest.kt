package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.interviewer.ProposalService
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration", matches="true")
class ResumeShareDatabaseTest {
    @Test fun `isolated shares enforce permissions freeze sanitize dedupe and serve anonymous expiring html`() {
        ConfigTable.IS_LOG_SQL_PARAM = false; ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR = false
        Solon.start(HrServerApp::class.java, arrayOf("--server.port=38133", "--dubbo.protocol.port=22333", "--solon.env=test",
            "--hr.worker.enabled=false", "--hr.agent-queue.enabled=false", "--hr.mail-capture.enabled=false", "--hr.offer.documents.enabled=false", "--hr.meeting.enabled=false", "--hr.livekit.enabled=false", "--hr.rtcTranscription.enabled=false", "--hr.wechat.message.enabled=false", "--hr.resume-share.enabled=true", "--hr.resume-share.public-base-url=https://share.example.test/hr/hr-server-test"))
        var isolated: IsolatedRecruitmentFixture? = null
        val http = HttpClient.newHttpClient()
        fun get(path: String, method: String = "GET") = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:38133${com.zz.platform.sd.hr.security.HttpPaths.contextPath}/$path")).method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
        try {
            isolated = IsolatedRecruitmentFixture()
            val db = RecruitmentDb.db()
            val ddl = javaClass.getResourceAsStream("/db/resume_share_schema.sql")!!.bufferedReader().use { it.readText() }
            ddl.split(';').filter { it.isNotBlank() }.forEach { RecruitmentDb.execute(db, it, emptyList()) }
            val staff = RecruitmentDb.query(getSysDb(), "select id,name from zz_user where code='root' and status=1").single()
            val root = RecruitmentDb.Actor(JobRules.positiveId(staff["id"]), staff["name"].toString(), "employee")
            val directory = object : ResumeShareDirectory {
                override fun available(employee: Long): Boolean {
                    assertTrue(employee > 0, "System account IDs must not reach recipient lookup")
                    return employee == root.id
                }
                override fun validate(employees: List<Long>) { check(employees.all(::available)) }
            }
            val shares = ResumeShareService(Solon.context().getBean(ApplicationService::class.java), Solon.context().getBean(ProposalService::class.java), Solon.context().getBean(AssetService::class.java), directory)
            val recipients = shares.recipients(emptyMap(), root)
            val expectedRecipients = RecruitmentDb.query(getSysDb(), "select count(distinct u.id) as total from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and u.id>0 and m.tenant_id=? and m.application_id=?", RecruitmentDb.scope).single()["total"].toString().toInt()
            assertEquals(expectedRecipients, recipients["total"])
            val recipientRows = recipients["rows"] as List<*>
            assertTrue(recipientRows.all { (it as Map<*, *>)["value"].toString().toLong() > 0 })
            // Read-only regression against system members; never alter shared employee data.
            val systemAccounts = RecruitmentDb.query(getSysDb(), "select distinct u.code from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and u.id<=0 and m.tenant_id=? and m.application_id=?", RecruitmentDb.scope)
            systemAccounts.forEach { account ->
                val filtered = shares.recipients(mapOf("search" to account["code"].toString()), root)
                assertTrue((filtered["rows"] as List<*>).all { (it as Map<*, *>)["value"].toString().toLong() > 0 })
            }
            val jobs = Solon.context().getBean(JobRepository::class.java)
            val job = jobs.save(mapOf("jobCode" to "SHARE_IT_${UUID.randomUUID().toString().take(8)}", "title" to "分享合成岗位（非真实招聘）", "departmentId" to jobs.departments().first()["id"], "categoryId" to JobTestFixtures.categoryId(), "location" to "合成地点", "headcount" to 1, "targetType" to "any", "education" to "any", "responsibilities" to "合成验证", "requirements" to "不涉及真实候选人"), JobAccess.Actor(root.id, root.name))
            val jobId = JobRules.positiveId(job["id"]); jobs.publish(jobId, 1, JobAccess.Actor(root.id, root.name))
            val version = JobRules.positiveId(jobs.detail(jobId)["publishedVersionId"])
            val appId = RecruitmentDb.tx { transaction ->
                val candidate = RecruitmentDb.insert(transaction, "hr_candidate", mapOf("name" to "分享合成应聘人", "phone" to "19" + RecruitmentDb.id().toString().takeLast(9), "status" to "active", "profile" to "{}", "revision" to 1), root)
                val asset = RecruitmentDb.insert(transaction, "hr_asset", mapOf("candidateId" to candidate, "kind" to "resume", "fileName" to "share-synthetic.pdf", "storageKey" to "synthetic-only-no-file", "mimeType" to "application/pdf", "byteSize" to 1, "sha256" to "0".repeat(64), "status" to "validated"), root)
                val resume = RecruitmentDb.insert(transaction, "hr_resume_version", mapOf("candidateId" to candidate, "assetId" to asset, "versionNo" to 1, "profile" to "{}", "resumeText" to "合成简历", "confirmed" to true), root)
                RecruitmentDb.insert(transaction, "hr_application", mapOf("resumeVersionId" to resume, "candidateId" to candidate, "jobId" to jobId, "jobVersionId" to version, "state" to "screening_pending", "currentRoundNo" to 1, "revision" to 1, "idempotencyKey" to UUID.randomUUID().toString(), "snapshot" to RecruitmentDb.encode(mapOf("profile" to mapOf("name" to "分享合成应聘人"), "job" to mapOf("title" to "合成岗位"), "resumeData" to mapOf("baseInfo" to mapOf("name" to "分享合成应聘人", "phone" to "13812345678", "email" to "synthetic@example.test"), "skills" to listOf("Kotlin"))))), root)
            }
            fun fail(code: Int, block: () -> Unit) { assertEquals(code, assertFailsWith<ZZException> { block() }.code) }
            val source = mapOf("sourceId" to appId.toString())
            val foreignTask = RecruitmentDb.tx { transaction -> RecruitmentDb.insert(transaction, "hr_appointment", mapOf("applicationRecordId" to appId, "candidateId" to JobRules.positiveId(RecruitmentDb.row(transaction, "hr_application", appId, "candidate_id")["candidateId"]), "roundNo" to 1, "mode" to "human", "state" to "confirmed", "revision" to 1, "startAt" to RecruitmentDb.now().plusDays(1), "endAt" to RecruitmentDb.now().plusDays(1).plusHours(1), "expiresAt" to RecruitmentDb.now().plusHours(12)), root) }
            fail(403) { shares.preview("interviewTaskList", mapOf("sourceId" to foreignTask.toString(), "taskKind" to "appointment"), root) }
            fail(400) { shares.preview("applicationList", source + ("html" to "injected"), root) }
            val preview = shares.preview("applicationList", source, root)
            fail(403) { shares.preview("applicationList", source, root.copy(type = "candidate")) }
            fail(403) { shares.preview("applicationList", source, root.copy(id = Long.MAX_VALUE)) }
            val input = source + mapOf("expectedSnapshotHash" to preview["snapshotHash"], "recipientIds" to listOf(root.id.toString()), "requestKey" to UUID.randomUUID().toString())
            val pool = Executors.newFixedThreadPool(2)
            val results = try { (1..2).map { pool.submit<Map<String, Any?>> { shares.create("applicationList", input, root) } }.map { it.get(30, TimeUnit.SECONDS) } } finally { pool.shutdownNow() }
            assertEquals(results[0]["id"], results[1]["id"])
            assertEquals("1", RecruitmentDb.query("select count(*) as n from hr_resume_share").single()["n"].toString())
            assertEquals("1", RecruitmentDb.query("select count(*) as n from hr_notification_task where event_type=?", listOf(ResumeShareRules.EVENT)).single()["n"].toString())
            val id = JobRules.positiveId(results[0]["id"])
            val noticeId = JobRules.positiveId(RecruitmentDb.query("select id from hr_notification_task where event_type=?", listOf(ResumeShareRules.EVENT)).single()["id"])
            val resendInput = source + mapOf("id" to id, "noticeId" to noticeId, "requestKey" to UUID.randomUUID().toString())
            fail(409) { shares.resend("applicationList", resendInput, root) }
            RecruitmentDb.tx { transaction -> RecruitmentDb.update(transaction, "hr_notification_task", noticeId, mapOf("state" to "failed"), root) }
            fail(403) { shares.resend("applicationList", resendInput, root.copy(id = Long.MAX_VALUE)) }
            RecruitmentDb.tx { transaction -> RecruitmentDb.update(transaction, "hr_notification_task", noticeId, mapOf("eventType" to "other_event"), root) }
            fail(403) { shares.resend("applicationList", resendInput, root) }
            RecruitmentDb.tx { transaction -> RecruitmentDb.update(transaction, "hr_notification_task", noticeId, mapOf("eventType" to ResumeShareRules.EVENT), root) }
            val resent = shares.resend("applicationList", resendInput, root)
            assertEquals(results[0]["link"], resent["link"]); assertEquals(results[0]["expiresAt"], resent["expiresAt"])
            shares.resend("applicationList", resendInput, root)
            assertEquals("2", RecruitmentDb.query("select count(*) as n from hr_notification_task where event_type=?", listOf(ResumeShareRules.EVENT)).single()["n"].toString())
            fail(409) { shares.resend("applicationList", resendInput + ("requestKey" to UUID.randomUUID().toString()), root) }
            assertEquals("failed", RecruitmentDb.row(db, "hr_notification_task", noticeId, "state")["state"])
            val token = results[0]["link"].toString().substringAfterLast('/')
            val frozen = shares.read(token)!!["snapshotHtml"].toString()
            assertContains(frozen, "Kotlin"); assertFalse(frozen.contains("13812345678")); assertFalse(frozen.contains("synthetic@example.test"))
            val payload = RecruitmentDb.query("select payload::text as payload from hr_notification_task where id=?", listOf(noticeId)).single()["payload"].toString()
            assertFalse(payload.contains(token))
            val response = get("resume-shares/$token")
            assertEquals(200, response.statusCode()); assertContains(response.body(), "分享合成应聘人"); assertContains(response.body(), "Kotlin")
            assertEquals("no-referrer", response.headers().firstValue("Referrer-Policy").orElse("")); assertContains(response.headers().firstValue("Cache-Control").orElse(""), "no-store")
            assertEquals(200, get("resume-shares/$token", "HEAD").statusCode()); assertEquals("", get("resume-shares/$token", "HEAD").body())
            assertEquals(405, get("resume-shares/$token", "POST").statusCode())
            assertEquals(404, get("resume-shares/${ResumeShareRules.token()}").statusCode())
            assertEquals(404, get("resume-shares/$token/asset").statusCode())
            assertEquals(401, get("hr/qw/applicationList/detail", "POST").statusCode())
            assertEquals(401, get("hr/qw/applicationList/shareResume", "POST").statusCode())
            assertEquals(401, get("hr/qw/resumeShareView/revoke", "POST").statusCode())
            fail(409) { shares.create("applicationList", input + ("recipientIds" to listOf("9223372036854775807")), root) }
            fail(403) { shares.revoke(mapOf("id" to id), root.copy(id = Long.MAX_VALUE)) }
            RecruitmentDb.tx { transaction -> RecruitmentDb.update(transaction, "hr_application", appId, mapOf("revision" to 2, "snapshot" to RecruitmentDb.encode(mapOf("resumeText" to "Changed secret 13998765432"))), root) }
            assertEquals(frozen, shares.read(token)!!["snapshotHtml"])
            fail(409) { shares.create("applicationList", input + ("requestKey" to UUID.randomUUID().toString()), root) }
            assertEquals("1", RecruitmentDb.query("select count(*) as n from hr_resume_share").single()["n"].toString())
            shares.revoke(mapOf("id" to id), root); shares.revoke(mapOf("id" to id), root)
            assertNull(shares.read(token)); assertEquals(404, get("resume-shares/$token").statusCode())
            assertTrue(RecruitmentDb.query("select state from hr_notification_task where event_type=?", listOf(ResumeShareRules.EVENT)).all { it["state"] == "cancelled" })
            fail(409) { shares.resend("applicationList", resendInput, root) }
            RecruitmentDb.tx { transaction -> RecruitmentDb.update(transaction, "hr_resume_share", id, mapOf("revokedAt" to null, "expiresAt" to RecruitmentDb.now().minusSeconds(1)), root) }
            assertNull(shares.read(token)); assertEquals(404, get("resume-shares/$token").statusCode())
            fail(409) { shares.resend("applicationList", resendInput, root) }
            assertTrue(RecruitmentDb.query("select current_schema() as schema").single()["schema"].toString().startsWith("hr_confirm_it_"))
        } finally { isolated?.close(); Solon.stop() }
    }
}
