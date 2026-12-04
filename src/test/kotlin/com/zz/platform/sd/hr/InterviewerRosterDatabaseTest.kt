package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.interviewer.InterviewerService
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Read-only regression against the platform roster, including reserved ID 0 identities. */
@EnabledIfSystemProperty(named="hr.integration", matches="true")
class InterviewerRosterDatabaseTest {
    @Test fun `reserved users do not break interviewer roster or scoped eligibility`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38085","--dubbo.protocol.port=22226","--hr.worker.enabled=false","--solon.env=test","--hr.interviewer.allow-root-fixture=false"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        try {
            val service=Solon.context().getBean(InterviewerService::class.java)
            val roster=service.employees().map{it["value"].toString().toLong()}.toSet()
            assertTrue(roster.all{it>0},"Reserved platform identities must not be offered as interviewers")
            val expected=RecruitmentDb.query(getSysDb(),"select u.id from zz_user u where u.id>0 and u.status=1 and exists(select 1 from zz_tenant_application_user m where m.user_id=u.id and m.tenant_id=? and m.application_id='hr') order by u.name,u.id limit 2000",listOf(RecruitmentDb.scope[0])).map{it["id"].toString().toLong()}.toSet()
            assertEquals(expected,roster,"Ordinary active HR members must remain selectable")
            val eligible=service.eligibleEmployeeIds()
            val expectedEligible=RecruitmentDb.query(getSysDb(),"select distinct u.id from zz_user u join zz_tenant_application_user m on m.user_id=u.id join zz_user_role r on r.user_id=u.id and r.tenant_id=m.tenant_id and r.application_id=m.application_id join zz_tenant_role t on t.tenant_id=r.tenant_id and t.application_id=r.application_id and t.role_id=r.role_id and t.status=1 where u.id>0 and u.status=1 and m.tenant_id=? and m.application_id='hr' and r.role_id='hr_interviewer'",listOf(RecruitmentDb.scope[0])).map{it["id"].toString().toLong()}.toSet()
            assertEquals(expectedEligible,eligible,"Eligibility must still require the HR interviewer role")
            assertFalse(0L in eligible)
            val root=RecruitmentDb.query(getSysDb(),"select u.id,u.name from zz_user u where u.status=1 and exists(select 1 from zz_user_role r where r.user_id=u.id and r.role_id='root') order by u.id limit 1").single()
            val actor=RecruitmentDb.Actor(root["id"].toString().toLong(),root["name"].toString(),"employee")
            assertEquals(actor.id in expectedEligible,actor.id in eligible,"Root follows its explicitly assigned interviewer role in the normal environment")
            val tasks=Solon.context().getBean(com.zz.platform.sd.hr.interviewer.ProposalService::class.java).tasks(actor)
            val appointments=tasks["appointments"] as List<*>
            val expectedAppointments=RecruitmentDb.query("select count(*) as n from hr_appointment a join hr_appointment_participant p on p.appointment_id=a.id and p.tenant_id=a.tenant_id and p.application_id=a.application_id join hr_application r on r.id=a.application_record_id where a.tenant_id=? and a.application_id=? and p.kind='employee' and p.participant_id=? and r.archived=false",RecruitmentDb.scope+actor.id).single()["n"].toString().toInt()
            assertEquals(expectedAppointments.coerceAtMost(200),appointments.size,"Root can read its assigned non-archived history without an interviewer role")
            Solon.cfg().setProperty("hr.interviewer.allow-root-fixture","true")
            val fixtureEligible=service.eligibleEmployeeIds()
            assertTrue(actor.id in fixtureEligible,"The explicit test-only root mechanism is retained")
            assertTrue(fixtureEligible.containsAll(expectedEligible))
            assertFalse(0L in fixtureEligible)
            Solon.cfg().setProperty("hr.interviewer.allow-root-fixture","false")
        } finally {
            try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
