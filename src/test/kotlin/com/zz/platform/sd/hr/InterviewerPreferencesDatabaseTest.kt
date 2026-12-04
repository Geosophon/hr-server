package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.interviewer.AvailableSlotService
import com.zz.platform.sd.hr.interviewer.InterviewerService
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Business writes use a disposable schema; only newly created synthetic employees receive roles. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class InterviewerPreferencesDatabaseTest {
    @Test fun `role roster defaults and personal preferences share revisioned admin data`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38086","--dubbo.protocol.port=22227","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.mail-capture.enabled=false","--solon.env=test","--hr.interviewer.allow-root-fixture=false"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        try {
            IsolatedRecruitmentFixture().use {
                OfferApprovalTestStaff().use { staff ->
                    val service=Solon.context().getBean(InterviewerService::class.java)
                    val slots=Solon.context().getBean(AvailableSlotService::class.java)
                    // Interviewers use platform roles, unlike Offer roles that also have a job-scope row.
                    fun interviewer()=staff.employee().also { actor ->
                        RecruitmentDb.execute(getSysDb(),"insert into zz_user_role(id,user_id,tenant_id,application_id,role_id) values(?,?,?,?,?)",listOf(RecruitmentDb.id(),actor.id)+RecruitmentDb.scope+HrAccess.INTERVIEWER)
                    }
                    val first=interviewer()
                    val second=interviewer()
                    val outsider=staff.employee()
                    fun profiles(employee:Long)=RecruitmentDb.query("select id,enabled,revision from hr_interviewer where tenant_id=? and application_id=? and employee_id=?",RecruitmentDb.scope+employee)
                    fun failure(code:Int,block:()->Unit){assertEquals(code,assertFailsWith<ZZException>{block()}.code)}
                    assertTrue(profiles(first.id).isEmpty())
                    val defaults=service.myAvailability(first)
                    val id=defaults["id"].toString().toLong()
                    assertEquals(true,defaults["configured"]);assertEquals(true,defaults["enabled"])
                    assertEquals(3,defaults["weeklyLimit"]);assertEquals("Asia/Shanghai",defaults["timezone"])
                    for(key in listOf("jobIds","includedRounds","excludedRounds","windows","exceptions"))assertTrue((defaults[key] as List<*>).isEmpty())
                    val category=JobTestFixtures.createJob(first)
                    assertFalse(slots.matched(RecruitmentDb.db(),id,category.toString().toLong()))
                    failure(403){service.myAvailability(outsider)}
                    failure(403){service.myAvailability(first.copy(type="candidate"))}
                    assertTrue(profiles(outsider.id).isEmpty())

                    val pool=Executors.newFixedThreadPool(2)
                    try {
                        val futures=(1..2).map{pool.submit(Callable{service.synchronizeRoster(RecruitmentDb.system)})}
                        futures.forEach{it.get(30,TimeUnit.SECONDS)}
                    } finally {pool.shutdownNow()}
                    assertEquals(1,profiles(first.id).size);assertEquals(1,profiles(second.id).size)
                    assertEquals(defaults["revision"],service.myAvailability(first)["revision"])
                    assertTrue(profiles(outsider.id).isEmpty())

                    val window=mapOf("weekday" to 1,"start" to "09:00","end" to "12:00")
                    val exception=mapOf("date" to "2026-11-02","start" to "09:00","end" to "10:00","available" to false,"reason" to "合成日期例外")
                    val mine=service.saveMine(mapOf("expectedRevision" to defaults["revision"],"jobIds" to listOf(category),"weeklyLimit" to 5,"includedRounds" to listOf(2,3),"excludedRounds" to listOf(1),"windows" to listOf(window),"exceptions" to listOf(exception)),first)
                    assertEquals(5,service.detail(id)["weeklyLimit"])
                    assertEquals(listOf(2,3),service.detail(id)["includedRounds"])
                    assertEquals(listOf(1),service.detail(id)["excludedRounds"])
                    val from=RecruitmentDb.now().plusDays(2).withHour(1).withMinute(0).withSecond(0).withNano(0)
                    val app=mapOf<String,Any?>("candidateId" to 1,"currentRoundNo" to 1,"state" to "waiting_interview")
                    assertTrue(slots.calculate(RecruitmentDb.db(),app,id,from,from.plusHours(1),manual=true).isEmpty())
                    assertTrue(slots.calculate(RecruitmentDb.db(),app+mapOf("currentRoundNo" to 2),id,from,from.plusHours(1),manual=true).isNotEmpty())
                    failure(400){service.saveMine(mapOf("expectedRevision" to mine["revision"],"includedRounds" to listOf(1)),first)}
                    assertEquals(mine["revision"],service.detail(id)["revision"])

                    for(key in listOf("jobIds","includedRounds","excludedRounds","windows","exceptions","revision"))assertEquals(mine[key],service.detail(id)[key])
                    assertTrue(slots.matched(RecruitmentDb.db(),id,category.toString().toLong()))
                    failure(409){service.saveMine(mapOf("expectedRevision" to defaults["revision"],"windows" to emptyList<Any>()),first)}
                    for(forbidden in listOf("id","employeeId","enabled"))failure(400){service.saveMine(mapOf("expectedRevision" to mine["revision"],forbidden to second.id),first)}
                    failure(400){service.saveMine(mapOf("expectedRevision" to mine["revision"],"weeklyLimit" to 31),first)}

                    val admin=service.save(mapOf("id" to id,"employeeId" to first.id,"expectedRevision" to mine["revision"],"jobIds" to listOf(category),"weeklyLimit" to 7,"windows" to listOf(window+mapOf("start" to "10:00")),"exceptions" to emptyList<Any>()),RecruitmentDb.system)
                    val read=service.myAvailability(first)
                    for(key in listOf("jobIds","includedRounds","excludedRounds","weeklyLimit","windows","exceptions","revision"))assertEquals(admin[key],read[key])
                    failure(409){service.saveMine(mapOf("expectedRevision" to mine["revision"],"weeklyLimit" to 2),first)}
                    val compatible=service.saveMine(mapOf("expectedRevision" to admin["revision"],"windows" to listOf(window),"exceptions" to listOf(exception)),first)
                    assertEquals(listOf(2,3),compatible["includedRounds"]);assertEquals(listOf(1),compatible["excludedRounds"]);assertEquals(7,compatible["weeklyLimit"]);assertEquals(admin["jobIds"],compatible["jobIds"])
                    val cleared=service.saveMine(mapOf("expectedRevision" to compatible["revision"],"jobIds" to emptyList<Any>(),"includedRounds" to emptyList<Any>(),"excludedRounds" to emptyList<Any>(),"weeklyLimit" to 4,"windows" to emptyList<Any>(),"exceptions" to emptyList<Any>()),first)
                    assertTrue((service.detail(id)["jobIds"] as List<*>).isEmpty())
                    assertEquals(emptyList<Int>(),service.detail(id)["includedRounds"]);assertEquals(emptyList<Int>(),service.detail(id)["excludedRounds"])
                    assertFalse(slots.matched(RecruitmentDb.db(),id,category.toString().toLong()))
                    failure(409){service.remove(mapOf("id" to id,"expectedRevision" to cleared["revision"]),RecruitmentDb.system)}

                    // Archived and foreign jobs cannot partially replace saved preferences.
                    val disabled=JobTestFixtures.createJob(first)
                    RecruitmentDb.execute("update hr_job set archived=true where id=?",listOf(disabled))
                    failure(409){service.saveMine(mapOf("expectedRevision" to cleared["revision"],"jobIds" to listOf(disabled)),first)}
                    assertEquals(cleared["revision"],service.detail(id)["revision"])
                    failure(404){service.saveMine(mapOf("expectedRevision" to cleared["revision"],"jobIds" to listOf(RecruitmentDb.id())),first)}

                    val stopped=service.save(mapOf("id" to id,"employeeId" to first.id,"expectedRevision" to cleared["revision"],"enabled" to false,"jobIds" to emptyList<Any>(),"weeklyLimit" to 4,"windows" to listOf(window),"exceptions" to listOf(exception)),RecruitmentDb.system)
                    service.synchronizeRoster(RecruitmentDb.system)
                    assertEquals(false,service.myAvailability(first)["configured"])
                    assertEquals(stopped,service.detail(id),"Roster refresh must preserve explicit HR disablement and all preferences")
                    failure(403){service.saveMine(mapOf("expectedRevision" to stopped["revision"],"windows" to emptyList<Any>()),first)}

                    // The old profile remains as history, but role removal blocks all personal access.
                    RecruitmentDb.execute(getSysDb(),"delete from zz_user_role where user_id=? and role_id=?",listOf(second.id,HrAccess.INTERVIEWER))
                    failure(403){service.myAvailability(second)}
                    failure(403){service.saveMine(mapOf("expectedRevision" to 1,"windows" to emptyList<Any>()),second)}
                    assertEquals(1,profiles(second.id).size)
                    RecruitmentDb.execute(getSysDb(),"update zz_user set status=0 where id=?",listOf(first.id))
                    failure(403){service.myAvailability(first)}
                }
            }
        } finally {try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
    }
}
