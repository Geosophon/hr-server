package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.settings.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Only synthetic business data in the existing disposable-schema fixture; workers cannot send. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class MeetingArrangementDatabaseTest {
    @Test fun `published company addresses feed editable physical interviews without rewriting history or duplicate notifications`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38135","--dubbo.protocol.port=22335","--solon.env=test","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.mail-capture.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.livekit.enabled=false","--hr.rtcTranscription.enabled=false","--hr.wechat.message.enabled=false"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        var isolated:IsolatedRecruitmentFixture?=null
        try{
            isolated=IsolatedRecruitmentFixture()
            val staff=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
            val root=RecruitmentDb.Actor(staff.getLong("id"),staff["name"].toString(),"employee")
            val company=Solon.context().getBean(CompanyService::class.java)
            val schedules=Solon.context().getBean(SchedulingService::class.java)
            val apps=Solon.context().getBean(ApplicationService::class.java)
            val meetings=Solon.context().getBean(TencentMeetings::class.java)
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val addresses=listOf("合成地址甲1号","合成地址乙2号")
            val intro=mapOf("name" to "合成公司（非真实）","summary" to "合成验证","content" to "测试线下面试地址列表","contact" to "合成联系信息","addresses" to addresses)
            val draft=company.save(intro,root)
            assertEquals(addresses,draft["addresses"]);assertEquals(emptyList(),CompanyAddresses.available(RecruitmentDb.db()))
            company.publish(mapOf("id" to draft["id"],"expectedRevision" to 1),root)
            assertEquals(addresses,CompanyAddresses.available(RecruitmentDb.db()))
            val job=jobs.save(mapOf("jobCode" to "MEET_IT_${UUID.randomUUID().toString().take(8)}","title" to "线下面试合成岗位","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成城市","targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "非真实招聘"),JobAccess.Actor(root.id,root.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(root.id,root.name))
            val version=JobRules.positiveId(jobs.detail(jobId)["publishedVersionId"])
            lateinit var candidate:RecruitmentDb.Actor
            val appId=RecruitmentDb.tx{db->
                val cid=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成应聘者","phone" to "19"+RecruitmentDb.id().toString().takeLast(9),"status" to "active","profile" to "{}","revision" to 1),root)
                candidate=RecruitmentDb.Actor(cid,"合成应聘者","candidate")
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),candidate)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成简历","confirmed" to true),candidate)
                RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to cid,"jobId" to jobId,"jobVersionId" to version,"resumeVersionId" to resume,"state" to "interview_scheduled","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("profile" to mapOf("name" to candidate.name),"job" to mapOf("title" to "合成岗位")))),candidate)
            }
            val start=RecruitmentDb.now().plusDays(2)
            val id=RecruitmentDb.tx{db->
                val id=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to candidate.id,"roundNo" to 1,"mode" to "human","state" to "confirmed","revision" to 1,"startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start,"meetingMode" to "manual","meetingState" to "manual_ready","meetingUrl" to "https://meeting.tencent.com/dm/synthetic"),root)
                for((kind,person) in listOf("candidate" to candidate.id,"employee" to root.id))RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to id,"kind" to kind,"participantId" to person,"confirmed" to true),root)
                id
            }
            fun physical(revision:Any?,address:String="本次修改后的合成会议室")=mapOf("id" to id,"expectedRevision" to revision,"meetingMode" to "offline","meetingAddress" to address,"verified" to true)
            fun fail(code:Int,block:()->Unit){assertEquals(code,assertFailsWith<ZZException>{block()}.code)}
            fail(403){schedules.meeting(physical(1),candidate)}
            fail(400){schedules.meeting(physical(1," "),root)}
            fail(409){schedules.meeting(physical(99),root)}
            schedules.meeting(physical(1),root)
            var appointment=schedules.row(id,root)
            assertEquals("offline",appointment["meetingMode"]);assertNull(appointment["meetingUrl"])
            assertEquals("本次修改后的合成会议室",appointment["meetingAddress"])
            assertEquals("pending",CalendarSync.info(RecruitmentDb.db(),id)?.get("state"))
            fun notices()=RecruitmentDb.query("select appointment_revision,event_type,recipient_kind,channel,state,payload::text as payload from hr_notification_task where appointment_id=?",listOf(id))
            val initial=notices();assertEquals(4,initial.count{it["eventType"]=="meeting_ready"})
            assertTrue(initial.all{RecruitmentDb.jsonMap(it["payload"])["meetingAddress"]==appointment["meetingAddress"]})
            val public=apps.candidateDetail(appId,candidate)
            val h5=(public["appointments"] as List<*>).single() as Map<*,*>
            assertEquals(appointment["meetingAddress"],h5["meetingAddress"]);assertNull(h5["meetingUrl"])
            fail(403){apps.candidateDetail(appId,candidate.copy(id=candidate.id+1))}
            schedules.meeting(physical(appointment["revision"]),root);assertEquals(initial.size,notices().size)
            val next=company.save(intro+("addresses" to listOf("新的公司默认地址")),root)
            company.publish(mapOf("id" to next["id"],"expectedRevision" to 1),root)
            assertEquals(listOf("新的公司默认地址"),CompanyAddresses.available(RecruitmentDb.db()))
            assertEquals("本次修改后的合成会议室",schedules.row(id,root)["meetingAddress"])
            schedules.meeting(physical(appointment["revision"],"再次修改地址"),root)
            appointment=schedules.row(id,root)
            assertEquals("再次修改地址",appointment["meetingAddress"])
            assertTrue(notices().filter{it["appointmentRevision"].toString()!=appointment["revision"].toString()}.all{it["state"]=="cancelled"})
            schedules.meeting(mapOf("id" to id,"expectedRevision" to appointment["revision"],"meetingUrl" to "https://meeting.tencent.com/dm/new_synthetic","verified" to true),root)
            appointment=schedules.row(id,root)
            assertEquals("manual",appointment["meetingMode"]);assertNull(appointment["meetingAddress"])
            schedules.meeting(physical(appointment["revision"]),root);appointment=schedules.row(id,root)
            meetings.request(mapOf("id" to id,"expectedRevision" to appointment["revision"]),root)
            appointment=schedules.row(id,root)
            assertEquals("auto",appointment["meetingMode"]);assertNull(appointment["meetingAddress"])
            assertTrue(notices().filter{it["state"]=="blocked"}.all{RecruitmentDb.jsonMap(it["payload"])["meetingAddress"]==null})
            val task=RecruitmentDb.query("select id from hr_meeting_task where appointment_id=? and appointment_revision=?",listOf(id,appointment["revision"])).single()
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(task["id"]),mapOf("state" to "unknown"),root)}
            fail(409){schedules.meeting(physical(appointment["revision"]),root)}
            assertEquals("auto",schedules.row(id,root)["meetingMode"])
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(task["id"]),mapOf("state" to "cancelled"),root);RecruitmentDb.update(db,"hr_appointment",id,mapOf("state" to "cancelled"),root)}
            fail(409){schedules.meeting(physical(appointment["revision"]),root)}
        }finally{
            try{isolated?.close()}finally{redis.shutdown(0,1,TimeUnit.SECONDS);Solon.stopBlock(false,0)}
        }
    }
}
