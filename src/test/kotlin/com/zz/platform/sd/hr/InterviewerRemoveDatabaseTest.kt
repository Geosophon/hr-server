package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.interviewer.InterviewerService
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** All writes/deletes are limited to new synthetic records; platform users and roles stay untouched. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class InterviewerRemoveDatabaseTest {
    @Test fun `remove enforces revision tenant and history while cleaning all preference rows`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38086","--dubbo.protocol.port=22227","--hr.worker.enabled=false","--solon.env=test"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val service=Solon.context().getBean(InterviewerService::class.java)
        val owned=mutableListOf<Pair<String,Long>>();var foreign:Pair<String,Long>?=null
        fun insert(table:String,data:Map<String,Any?>):Long=RecruitmentDb.tx{db->RecruitmentDb.insert(db,table,data,RecruitmentDb.system)}.also{owned+=table to it}
        fun erase(table:String,id:Long){RecruitmentDb.tx{db->RecruitmentDb.execute(db,"delete from $table where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+id)}}
        fun count(table:String,id:Long)=RecruitmentDb.query("select count(*) as n from $table where tenant_id=? and application_id=? and interviewer_id=?",RecruitmentDb.scope+id).single()["n"].toString().toInt()
        try {
            val employee=RecruitmentDb.id()
            val profileData=mapOf("employeeId" to employee,"employeeName" to "删除回归（非真人）","enabled" to true,"weeklyLimit" to 3,"timezone" to "Asia/Shanghai","revision" to 1)
            val profile=insert("hr_interviewer",profileData)
            val category=RecruitmentDb.query("select id from hr_job_category where tenant_id=? and application_id=? order by id limit 1",RecruitmentDb.scope).single()["id"].toString().toLong()
            insert("hr_interviewer_category",mapOf("interviewerId" to profile,"categoryId" to category,"enabled" to true))
            for(enabled in listOf(true,false))insert("hr_interviewer_availability",mapOf("interviewerId" to profile,"weekday" to 1,"startMinute" to 540,"endMinute" to 720,"enabled" to enabled))
            insert("hr_interviewer_exception",mapOf("interviewerId" to profile,"dateLocal" to LocalDate.of(2026,10,13),"startMinute" to 540,"endMinute" to 720,"available" to false,"reason" to "合成例外","enabled" to true))
            val request=mapOf("id" to profile,"expectedRevision" to 1)
            assertEquals(409,assertFailsWith<ZZException>{service.remove(request+("expectedRevision" to 2),RecruitmentDb.system)}.code)
            assertEquals(400,assertFailsWith<ZZException>{service.remove(request+("employeeId" to employee),RecruitmentDb.system)}.code)
            assertEquals(2,count("hr_interviewer_availability",profile))

            // References are attached to a new closed, archived synthetic application only.
            val version=RecruitmentDb.query("select id,job_id from hr_job_version where tenant_id=? and application_id=? order by id limit 1",RecruitmentDb.scope).single()
            val seed=RecruitmentDb.id()
            val candidate=insert("hr_candidate",mapOf("phone" to "00"+seed.toString().takeLast(9),"name" to "删除回归（非真人）","profile" to "{}","status" to "active","revision" to 1))
            val asset=insert("hr_asset",mapOf("candidateId" to candidate,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"))
            val resume=insert("hr_resume_version",mapOf("candidateId" to candidate,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "删除回归，不含真实人员","confirmed" to true))
            val application=insert("hr_application",mapOf("candidateId" to candidate,"jobId" to version["jobId"].toString().toLong(),"jobVersionId" to version["id"].toString().toLong(),"resumeVersionId" to resume,"state" to "closed","archived" to true,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to "{}"))
            val start=RecruitmentDb.now().plusDays(30)
            val proposal=insert("hr_schedule_proposal",mapOf("applicationRecordId" to application,"interviewerId" to profile,"roundNo" to 1,"mode" to "human","sourceRevision" to 1,"interviewerRevision" to 1,"durationMinutes" to 30,"rangeStart" to start,"rangeEnd" to start.plusHours(1),"expiresAt" to start,"state" to "cancelled","revision" to 1))
            val cancelledHistory=assertFailsWith<ZZException>{service.remove(request,RecruitmentDb.system)}
            assertEquals(409,cancelledHistory.code)
            assertTrue(cancelledHistory.message.orEmpty().contains("排期 1 条、面试邀约 0 条"))
            erase("hr_schedule_proposal",proposal)
            val appointmentData=mapOf("applicationRecordId" to application,"candidateId" to candidate,"roundNo" to 1,"mode" to "human","state" to "cancelled","revision" to 1,"startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start,"meetingState" to "unprepared")
            val appointment=insert("hr_appointment",appointmentData+("interviewerId" to profile))
            assertEquals(409,assertFailsWith<ZZException>{service.remove(request,RecruitmentDb.system)}.code)
            erase("hr_appointment",appointment)
            val legacy=insert("hr_appointment",appointmentData)
            val participant=insert("hr_appointment_participant",mapOf("appointmentId" to legacy,"kind" to "employee","participantId" to employee,"confirmed" to false))
            assertEquals(409,assertFailsWith<ZZException>{service.remove(request,RecruitmentDb.system)}.code)
            assertEquals(2,count("hr_interviewer_availability",profile))
            erase("hr_appointment_participant",participant);erase("hr_appointment",legacy)

            assertEquals(true,service.remove(request,RecruitmentDb.system)["removed"])
            assertEquals(404,assertFailsWith<ZZException>{service.detail(profile)}.code)
            for(table in listOf("hr_interviewer_category","hr_interviewer_availability","hr_interviewer_exception"))assertEquals(0,count(table,profile))
            val audit=RecruitmentDb.query("select id,metadata from hr_audit where tenant_id=? and application_id=? and entity_type='interviewer' and entity_id=? and operation='remove_interviewer'",RecruitmentDb.scope+profile).single()
            owned+="hr_audit" to audit["id"].toString().toLong()
            assertEquals(employee.toString(),RecruitmentDb.jsonMap(audit["metadata"])["employeeId"].toString())
            val other=insert("hr_interviewer",profileData+mapOf("employeeId" to RecruitmentDb.id(),"enabled" to false))
            val otherTenant="remove_test_$other";foreign=otherTenant to other
            RecruitmentDb.tx{db->RecruitmentDb.execute(db,"update hr_interviewer set tenant_id=? where tenant_id=? and application_id=? and id=?",listOf(otherTenant)+RecruitmentDb.scope+other)}
            assertEquals(404,assertFailsWith<ZZException>{service.remove(mapOf("id" to other,"expectedRevision" to 1),RecruitmentDb.system)}.code)
        } finally {
            try{RecruitmentDb.tx{db->
                foreign?.let{(tenant,id)->RecruitmentDb.execute(db,"delete from hr_interviewer where tenant_id=? and application_id='hr' and id=?",listOf(tenant,id))}
                for((table,id) in owned.asReversed())RecruitmentDb.execute(db,"delete from $table where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+id)
            }}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
