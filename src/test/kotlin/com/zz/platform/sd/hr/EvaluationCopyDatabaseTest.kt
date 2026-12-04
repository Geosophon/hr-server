package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Business writes stay in a disposable schema; disposable identities have no roles or menu permissions. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class EvaluationCopyDatabaseTest {
    private class CopyReaders:AutoCloseable {
        private val rows=mutableListOf<Pair<String,Long>>()
        private fun add(table:String,values:Map<String,Any?>):Long {
            val id=RecruitmentDb.id();val row=mapOf("id" to id)+values
            RecruitmentDb.execute(getSysDb(),"insert into $table (${row.keys.joinToString()}) values (${row.keys.joinToString{"?"}})",row.values.toList())
            rows+=table to id;return id
        }
        fun employee(status:Int=1,tenant:String="zz",application:String="hr"):RecruitmentDb.Actor {
            val now=RecruitmentDb.now()
            val id=add("zz_user",mapOf("code" to "copy_it_"+UUID.randomUUID().toString().take(12),"name" to "评价抄送合成接收人（非真人）","status" to status,"founder" to 0,"founder_name" to "合成验证","found_time" to now,"updater" to 0,"updater_name" to "合成验证","update_time" to now))
            add("zz_tenant_application_user",mapOf("user_id" to id,"tenant_id" to tenant,"application_id" to application))
            return RecruitmentDb.Actor(id,"评价抄送合成接收人（非真人）","employee")
        }
        fun disable(actor:RecruitmentDb.Actor){RecruitmentDb.execute(getSysDb(),"update zz_user set status=0 where id=?",listOf(actor.id))}
        fun removeMembership(actor:RecruitmentDb.Actor){RecruitmentDb.execute(getSysDb(),"delete from zz_tenant_application_user where user_id=?",listOf(actor.id))}
        override fun close(){
            for((table,id) in rows.asReversed())RecruitmentDb.execute(getSysDb(),"delete from $table where id=?",listOf(id))
            for((table,id) in rows)check(RecruitmentDb.query(getSysDb(),"select id from $table where id=?",listOf(id)).isEmpty())
        }
    }
    @Test fun `formal evaluation copies rollback dedupe enforce ownership and revalidate file tickets`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38129","--dubbo.protocol.port=22329","--solon.env=test",
            "--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.mail-capture.enabled=false",
            "--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.livekit.enabled=false",
            "--hr.rtcTranscription.enabled=false","--hr.wechat.message.enabled=false","--hr.evaluation-copy.enabled=true"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        var isolated:IsolatedRecruitmentFixture?=null
        var readers:CopyReaders?=null
        val assets=Solon.context().getBean(AssetService::class.java)
        var key:String?=null
        try {
            isolated=IsolatedRecruitmentFixture()
            assertTrue(RecruitmentDb.query("select current_schema() as schema").single()["schema"].toString().startsWith("hr_confirm_it_"))
            val staff=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root' and status=1").single()
            val root=RecruitmentDb.Actor(JobRules.positiveId(staff["id"]),staff["name"].toString(),"employee")
            assertTrue(HrAccess.member(root));assertTrue(HrAccess.root(root))
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val management=Solon.context().getBean(RecruitmentService::class.java)
            val job=jobs.save(mapOf("jobCode" to "COPY_IT_${UUID.randomUUID().toString().take(8)}","title" to "评价抄送合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "不涉及真实候选人"),JobAccess.Actor(root.id,root.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(root.id,root.name))
            val jobVersion=JobRules.positiveId(jobs.detail(jobId)["publishedVersionId"])
            val bytes="synthetic resume only".toByteArray();key=assets.storeResumeFragment(bytes)
            data class Record(val app:Long,val appointment:Long,val asset:Long,val candidate:Long)
            fun seed(status:String="active"):Record=RecruitmentDb.tx{db->
                val candidate=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "抄送合成应聘人","phone" to "19"+RecruitmentDb.id().toString().takeLast(9),"status" to status,"profile" to "{}","revision" to 1),root)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate,"kind" to "resume","fileName" to "synthetic.txt.pdf","storageKey" to key,"mimeType" to "application/pdf","byteSize" to bytes.size,"sha256" to "0".repeat(64),"status" to "validated"),root)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成简历","confirmed" to true),root)
                val app=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate,"jobId" to jobId,"jobVersionId" to jobVersion,"resumeVersionId" to resume,"state" to "interview_scheduled","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("assetId" to asset.toString(),"profile" to mapOf("name" to "合成应聘人"),"job" to mapOf("title" to "合成岗位"),"resumeText" to "合成简历","internalSecret" to "must never reach copy recipient"))),root)
                val appointment=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to app,"candidateId" to candidate,"roundNo" to 1,"mode" to "human","state" to "confirmed","revision" to 1,"startAt" to RecruitmentDb.now().minusHours(2),"endAt" to RecruitmentDb.now().minusHours(1),"expiresAt" to RecruitmentDb.now().plusHours(1)),root)
                RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to appointment,"kind" to "employee","participantId" to root.id,"confirmed" to true),root)
                RecruitmentDb.update(db,"hr_application",app,mapOf("currentAppointmentId" to appointment),root)
                Record(app,appointment,asset,candidate)
            }
            fun fail(code:Int,block:()->Unit){assertEquals(code,assertFailsWith<ZZException>{block()}.code)}
            fun count(table:String,where:String,values:List<Any?>)=RecruitmentDb.query("select count(*) as n from $table where $where",values).single()["n"].toString().toInt()
            val record=seed()
            val submit=mapOf("appointmentId" to record.appointment,"expectedAppointmentRevision" to 1,"score" to 8.5,"recommendation" to "reject","content" to "合成正式评价","evaluationDetails" to (EvaluationTemplate.factors.keys.associateWith{"合成面试依据"}+("jobResponsibilities" to "合成入职职责")))
            fail(400){management.completeEvaluation(submit+mapOf("ccEmployeeIds" to listOf("9223372036854775807")),root)}
            assertEquals("confirmed",RecruitmentDb.row(RecruitmentDb.db(),"hr_appointment",record.appointment,"id,state")["state"])
            assertEquals(0,count("hr_evaluation","appointment_id=?",listOf(record.appointment)))
            assertEquals(0,count("hr_notification_task","application_record_id=?",listOf(record.app)))
            management.completeEvaluation(submit+mapOf("ccEmployeeIds" to listOf(root.id.toString(),root.id.toString())),root)
            assertEquals("closed",RecruitmentDb.row(RecruitmentDb.db(),"hr_application",record.app,"id,state")["state"])
            val evaluation=JobRules.positiveId(RecruitmentDb.query("select id from hr_evaluation where appointment_id=?",listOf(record.appointment)).single()["id"])
            val sent=EvaluationCopies.sent(mapOf("evaluationId" to evaluation),root)
            assertEquals(1,sent.size);assertEquals("pending",sent.single()["notificationState"])
            val copy=sent.single()["id"]
            val detail=EvaluationCopies.detail(mapOf("id" to copy),root,assets)
            assertEquals("合成正式评价",RecruitmentDb.jsonMap(detail["evaluation"])["content"])
            assertFalse(RecruitmentDb.jsonMap(detail["snapshot"]).containsKey("internalSecret"))
            assertNotNull(EvaluationCopies.sent(mapOf("evaluationId" to evaluation),root).single()["readAt"])
            val task=RecruitmentDb.query("select id,application_record_id,event_type,recipient_kind,recipient_id,channel,payload::text as payload from hr_notification_task where event_type=?",listOf(EvaluationCopies.EVENT)).single()
            assertNull(EvaluationCopies.validate(task,assets)) // Validate only; never invoke delivery.
            val pool=Executors.newFixedThreadPool(2)
            try{val futures=(1..2).map{pool.submit{EvaluationCopies.append(mapOf("evaluationId" to evaluation,"ccEmployeeIds" to listOf(root.id.toString())),root)}};futures.forEach{it.get(20,TimeUnit.SECONDS)}}finally{pool.shutdownNow()}
            assertEquals(1,count("hr_evaluation_copy","evaluation_id=?",listOf(evaluation)))
            assertEquals(1,count("hr_notification_task","event_type=?",listOf(EvaluationCopies.EVENT)))
            fail(403){EvaluationCopies.append(mapOf("evaluationId" to evaluation,"ccEmployeeIds" to emptyList<String>()),root.copy(id=Long.MAX_VALUE))}
            fail(403){EvaluationCopies.detail(mapOf("id" to copy),root.copy(type="candidate"),assets)}
            fail(403){EvaluationCopies.detail(mapOf("id" to copy),root.copy(id=Long.MAX_VALUE),assets)}
            val other=seed("offline")
            fail(403){EvaluationCopies.requireAsset(JobRules.positiveId(copy),other.asset,root,assets)}
            val permit=assets.downloadTicket(record.asset,root,evaluationCopyId=JobRules.positiveId(copy))
            assets.content(permit["ticket"].toString()).content.use{assertContentEquals(bytes,it.readBytes())}
            fail(401){assets.content(permit["ticket"].toString())}
            val stale=assets.downloadTicket(record.asset,root,evaluationCopyId=JobRules.positiveId(copy))
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",record.app,mapOf("archived" to true),root)}
            fail(403){assets.content(stale["ticket"].toString())}
            assertEquals("blocked",EvaluationCopies.validate(task,assets)?.state)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",record.app,mapOf("archived" to false),root)}
            RecruitmentDb.execute("update hr_evaluation_copy set tenant_id='other' where id=?",listOf(JobRules.positiveId(copy)))
            fail(403){EvaluationCopies.detail(mapOf("id" to copy),root,assets)}
            RecruitmentDb.execute("update hr_evaluation_copy set tenant_id='zz' where id=?",listOf(JobRules.positiveId(copy)))
            // Offline intake candidates are still valid recruitment subjects before identity binding.
            management.completeEvaluation(submit+mapOf("appointmentId" to other.appointment,"recommendation" to "hire","ccEmployeeIds" to listOf(root.id.toString())),root)
            assertEquals(2,count("hr_evaluation_copy","recipient_id=?",listOf(root.id)))
            readers=CopyReaders()
            val reader=readers.employee();val unreceived=readers.employee()
            val disabled=readers.employee(status=0);val otherTenant=readers.employee(tenant="copy_other");val otherApplication=readers.employee(application="copy_other")
            val eligible=EvaluationCopies.recipients(root).map{it["value"].toString()}
            assertTrue(reader.id.toString() in eligible);assertTrue(unreceived.id.toString() in eligible)
            for(invalid in listOf(disabled,otherTenant,otherApplication)) {
                assertFalse(invalid.id.toString() in eligible)
                fail(400){EvaluationCopies.append(mapOf("evaluationId" to evaluation,"ccEmployeeIds" to listOf(invalid.id.toString())),root)}
            }
            EvaluationCopies.append(mapOf("evaluationId" to evaluation,"ccEmployeeIds" to listOf(reader.id.toString())),root)
            val received=EvaluationCopies.sent(mapOf("evaluationId" to evaluation),root).single{it["recipientId"].toString()==reader.id.toString()}["id"]
            assertEquals("合成正式评价",RecruitmentDb.jsonMap(EvaluationCopies.detail(mapOf("id" to received),reader,assets)["evaluation"])["content"])
            fail(403){EvaluationCopies.detail(mapOf("id" to copy),reader,assets)}
            fail(403){EvaluationCopies.sent(mapOf("evaluationId" to evaluation),reader)}
            fail(403){EvaluationCopies.detail(mapOf("id" to received),unreceived,assets)}
            fail(403){EvaluationCopies.download(mapOf("id" to received,"assetId" to record.asset),unreceived,assets)}
            val readerTask=RecruitmentDb.query("select application_record_id,event_type,recipient_kind,recipient_id,channel,payload::text as payload from hr_notification_task where recipient_id=? and event_type=?",listOf(reader.id,EvaluationCopies.EVENT)).single()
            assertNull(EvaluationCopies.validate(readerTask,assets))
            // Exercise the real session interceptor, Mapping, Dataset and asset transport with no roles.
            val sessions=Solon.context().getBean(com.zz.platform.sd.core.tool.SessionTool::class.java)
            val user=com.zz.platform.sd.core.model.User(code="copy_http",name=reader.name,status=1).apply{id=reader.id}
            val session=com.zz.platform.sd.core.model.Session(UUID.randomUUID().toString(),java.util.Date(System.currentTimeMillis()+60000),user,emptyList(),com.zz.platform.sd.core.model.Tenant(tenantId="zz"),com.zz.platform.sd.core.model.Application(applicationId="hr"))
            val bucket=redis.getBucket<com.zz.platform.sd.core.model.Session>(sessions.getSessionKey(session.sessionId))
            bucket.set(session,java.time.Duration.ofMinutes(1))
            try {
                val client=java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build()
                val base="http://127.0.0.1:38129"+Solon.cfg().get("server.context-path")
                fun request(button:String,input:Map<String,Any?>,sessionId:String=session.sessionId):Map<String,Any?> {
                    val builder=java.net.http.HttpRequest.newBuilder(java.net.URI("$base/hr/qw/evaluationCopyView/$button"))
                        .timeout(java.time.Duration.ofSeconds(10)).header("Content-Type","application/json")
                    if(sessionId.isNotBlank())builder.header("sessionId",sessionId)
                    val response=client.send(builder.POST(java.net.http.HttpRequest.BodyPublishers.ofString(RecruitmentDb.encode(input))).build(),java.net.http.HttpResponse.BodyHandlers.ofString())
                    return RecruitmentDb.jsonMap(response.body())
                }
                assertEquals("200",request("detail",mapOf("evaluationCopy.detail" to mapOf("id" to received)))["code"].toString())
                assertEquals("403",request("detail",mapOf("evaluationCopy.detail" to mapOf("id" to copy)))["code"].toString())
                assertEquals("401",request("detail",mapOf("evaluationCopy.detail" to mapOf("id" to received)),"")["code"].toString())
                val download=request("download",mapOf("evaluationCopy.download" to mapOf("id" to received,"assetId" to record.asset)))
                assertEquals("200",download["code"].toString())
                val result=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(download["data"])["evaluationCopy.download"])
                val ticket=if(result["data"] is Map<*,*>)RecruitmentDb.jsonMap(result["data"]) else result
                assertNotNull(ticket["ticket"])
                assets.content(ticket["ticket"].toString()).content.use{assertContentEquals(bytes,it.readBytes())}
            } finally {bucket.delete()}
            val readable=assets.downloadTicket(record.asset,reader,evaluationCopyId=JobRules.positiveId(received))
            assets.content(readable["ticket"].toString()).content.use{assertContentEquals(bytes,it.readBytes())}
            val formal=seed()
            management.completeEvaluation(submit+mapOf("appointmentId" to formal.appointment,"recommendation" to "hire","ccEmployeeIds" to listOf(reader.id.toString())),root)
            assertEquals(2,count("hr_evaluation_copy","recipient_id=?",listOf(reader.id)))
            val revoked=assets.downloadTicket(record.asset,reader,evaluationCopyId=JobRules.positiveId(received))
            readers.disable(reader)
            fail(403){assets.content(revoked["ticket"].toString())}
            assertFalse(reader.id.toString() in EvaluationCopies.recipients(root).map{it["value"].toString()})
            fail(403){EvaluationCopies.detail(mapOf("id" to received),reader,assets)}
            assertEquals("blocked",EvaluationCopies.validate(readerTask,assets)?.state)
            EvaluationCopies.append(mapOf("evaluationId" to evaluation,"ccEmployeeIds" to listOf(unreceived.id.toString())),root)
            val removed=EvaluationCopies.sent(mapOf("evaluationId" to evaluation),root).single{it["recipientId"].toString()==unreceived.id.toString()}["id"]
            val removedTicket=assets.downloadTicket(record.asset,unreceived,evaluationCopyId=JobRules.positiveId(removed))
            readers.removeMembership(unreceived)
            fail(403){EvaluationCopies.detail(mapOf("id" to removed),unreceived,assets)}
            fail(403){assets.content(removedTicket["ticket"].toString())}
            Solon.cfg().setProperty("hr.evaluation-copy.enabled","false")
            try{fail(503){EvaluationCopies.detail(mapOf("id" to copy),root,assets)};assertEquals("COPY_PAUSED",EvaluationCopies.validate(task,assets)?.code)}finally{Solon.cfg().setProperty("hr.evaluation-copy.enabled","true")}
        }finally{
            try{readers?.close()}finally{try{key?.let(assets::discardResumeFragment)}finally{try{isolated?.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}}
        }
    }
}
