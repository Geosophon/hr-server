package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.interviewer.*
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class InterviewerJobDatabaseTest {
    @Test fun `precise scopes survive publication and all editors share optimistic concurrency`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38088","--dubbo.protocol.port=22229","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.mail-capture.enabled=false","--solon.env=test","--hr.interviewer.allow-root-fixture=false"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        try {
            IsolatedRecruitmentFixture().use {
                OfferApprovalTestStaff().use { staff ->
                    val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code=?",listOf("root")).single()
                    val hr=RecruitmentDb.Actor(JobRules.positiveId(root["id"]),root["name"].toString(),"employee")
                    val scopes=Solon.context().getBean(InterviewerJobService::class.java)
                    val people=Solon.context().getBean(InterviewerService::class.java)
                    val jobs=Solon.context().getBean(JobRepository::class.java)
                    val actor=JobAccess.Actor(hr.id,hr.name)
                    val employee=staff.employee()
                    RecruitmentDb.execute(getSysDb(),"insert into zz_user_role(id,user_id,tenant_id,application_id,role_id) values(?,?,?,?,?)",listOf(RecruitmentDb.id(),employee.id)+RecruitmentDb.scope+HrAccess.INTERVIEWER)
                    people.synchronizeRoster(hr,employee.id)
                    var person=people.myAvailability(employee)
                    val iid=JobRules.positiveId(person["id"])
                    val category=JobTestFixtures.categoryId()
                    val draft=mapOf<String,Any?>("jobCode" to "SCOPE_${System.currentTimeMillis()}","title" to "精确范围合成职位","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","targetType" to "any","education" to "any","responsibilities" to "合成职责","requirements" to "合成要求","categoryId" to category)
                    val a=JobRules.positiveId(jobs.save(draft,actor)["id"])
                    val b=JobRules.positiveId(jobs.save(draft+mapOf("jobCode" to "SCOPE_B_$a"),actor)["id"])
                    fun assigned(id:Long)=scopes.detail(id)["interviewerIds"] as List<*>
                    fun save(id:Long,ids:List<Long>,revision:Any?=scopes.detail(id)["interviewerRevision"]) = scopes.save(mapOf("id" to id,"expectedInterviewerRevision" to revision,"interviewerIds" to ids),people.eligibleEmployeeIds(),hr)
                    assertTrue(assigned(a).isEmpty());assertTrue(assigned(b).isEmpty())
                    save(a,listOf(iid))
                    assertTrue(scopes.matched(RecruitmentDb.db(),iid,a))
                    assertFalse(scopes.matched(RecruitmentDb.db(),iid,b),"Same category must not expand job coverage")
                    assertEquals(listOf(a.toString()),people.myAvailability(employee)["jobIds"])
                    assertEquals(1,jobs.detail(a)["revision"],"Scope changes must not edit job content")
                    assertTrue(jobs.history(a).isEmpty())
                    val scopeRevision=scopes.detail(a)["interviewerRevision"]
                    repeat(3) {
                        val current=jobs.detail(a)
                        val published=jobs.publish(a,current["revision"].toString().toInt(),actor)
                        jobs.close(a,published["revision"].toString().toInt(),actor)
                        jobs.save(draft+mapOf("id" to a,"expectedRevision" to jobs.detail(a)["revision"],"title" to "修改后的合成职位 $it"),actor)
                        assertEquals(listOf(iid.toString()),assigned(a))
                        assertEquals(scopeRevision,scopes.detail(a)["interviewerRevision"])
                    }
                    val staleProfile=person["revision"]
                    assertEquals(409,assertFailsWith<ZZException>{people.saveMine(mapOf("expectedRevision" to staleProfile,"jobIds" to emptyList<String>()),employee)}.code)
                    person=people.myAvailability(employee)
                    val staleJob=scopes.detail(a)["interviewerRevision"]
                    people.saveMine(mapOf("expectedRevision" to person["revision"],"jobIds" to listOf(b),"windows" to emptyList<Any>(),"exceptions" to emptyList<Any>()),employee)
                    assertTrue(assigned(a).isEmpty());assertEquals(listOf(iid.toString()),assigned(b))
                    assertEquals(409,assertFailsWith<ZZException>{save(a,listOf(iid),staleJob)}.code)
                    val before=scopes.detail(b)["interviewerRevision"]
                    save(b,listOf(iid));assertEquals(before,scopes.detail(b)["interviewerRevision"],"Identical scope save is a no-op")
                    val pool=Executors.newFixedThreadPool(2)
                    val revision=scopes.detail(a)["interviewerRevision"]
                    try {
                        val results=pool.invokeAll(List(2){Callable{runCatching{save(a,listOf(iid),revision)}}}).map{it.get()}
                        assertEquals(1,results.count{it.isSuccess});assertEquals(1,results.count{it.isFailure})
                    }finally{pool.shutdownNow()}
                    val outsider=staff.employee()
                    people.synchronizeRoster(hr)
                    assertFalse(people.eligibleEmployeeIds().contains(outsider.id))
                    assertEquals(400,assertFailsWith<ZZException>{save(a,listOf(iid,iid))}.code)
                    assertEquals(404,assertFailsWith<ZZException>{save(a,listOf(RecruitmentDb.id()))}.code)
                    val profile=people.detail(iid)
                    people.save(profile.filterKeys{it in setOf("id","employeeId","enabled","weeklyLimit","jobIds","includedRounds","excludedRounds","windows","exceptions")}+mapOf("expectedRevision" to profile["revision"],"enabled" to false),hr)
                    assertEquals(listOf(iid.toString()),assigned(a),"Disablement retains configuration")
                    save(a,emptyList())
                    assertEquals(409,assertFailsWith<ZZException>{save(a,listOf(iid))}.code)
                    // A partial upgrade must stop explicitly; it must never use category fallback.
                    RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_interviewer_category",mapOf("interviewerId" to iid,"categoryId" to category,"enabled" to true),hr)}
                    assertEquals(503,assertFailsWith<ZZException>{scopes.requireReady()}.code)
                }
            }
        }finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
    }
}
