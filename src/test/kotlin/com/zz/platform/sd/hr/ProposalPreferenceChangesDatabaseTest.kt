package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.interviewer.*
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ProposalPreferenceChangesDatabaseTest {
    @Test fun `issued tasks survive preference changes while conflicts and account permissions remain enforced`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38088","--dubbo.protocol.port=22229","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.mail-capture.enabled=false","--solon.env=test","--hr.interviewer.allow-root-fixture=true"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        try {
            IsolatedRecruitmentFixture().use {
                OfferApprovalTestStaff().use { staff ->
                    val employee=staff.employee()
                    RecruitmentDb.execute(getSysDb(),"insert into zz_user_role(id,user_id,tenant_id,application_id,role_id) values(?,?,?,?,?)",listOf(RecruitmentDb.id(),employee.id)+RecruitmentDb.scope+HrAccess.INTERVIEWER)
                    val user=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
                    val hr=RecruitmentDb.Actor(user.getLong("id"),user["name"].toString(),"employee")
                    val people=Solon.context().getBean(InterviewerService::class.java)
                    val plans=Solon.context().getBean(ProposalService::class.java)
                    val apps=Solon.context().getBean(ApplicationService::class.java)
                    val jobs=Solon.context().getBean(JobRepository::class.java)
                    val category=RecruitmentDb.query("select c.id,c.parent_id from hr_job_category c join hr_job_category p on p.id=c.parent_id where c.tenant_id=? and c.application_id=? and c.status='enabled' and p.status='enabled' order by c.id limit 1",RecruitmentDb.scope).single()
                    val windows=(1..7).map{mapOf("weekday" to it,"start" to "09:00","end" to "18:00")}
                    var person=people.save(mapOf("employeeId" to employee.id,"enabled" to true,"weeklyLimit" to 30,"jobIds" to emptyList<Any>(),"windows" to windows,"exceptions" to emptyList<Any>()),hr)
                    val profileId=JobRules.positiveId(person["id"])
                    fun preferences(extra:Map<String,Any?> = emptyMap()) {
                        person=people.save(person.filterKeys{it in setOf("id","employeeId","enabled","weeklyLimit","jobIds","windows","exceptions","includedRounds","excludedRounds")}+mapOf("expectedRevision" to person["revision"])+extra,hr)
                    }
                    val job=jobs.save(mapOf("jobCode" to "PREF_${System.currentTimeMillis()}","title" to "配置变更排期合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "验证面试确认事务","requirements" to "只使用合成资料","categoryId" to category["id"],"firstInterviewMode" to "human"),JobAccess.Actor(hr.id,hr.name))
                    val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(hr.id,hr.name))
                    person=JobTestFixtures.assign(person,JobRules.positiveId(job["id"]))
                    val jobVersion=RecruitmentDb.query("select published_version_id from hr_job where id=?",listOf(jobId)).single()["publishedVersionId"]
                    val start=ScheduleMath.midnight(ScheduleMath.week(RecruitmentDb.now()).plusDays(21)).plusHours(10)
                    var previewChecked=false
                    fun proposal():Pair<Map<String,Any?>,RecruitmentDb.Actor> {
                        val candidate=RecruitmentDb.Actor(RecruitmentDb.id(),"配置变更合成应聘者（非真人）","candidate")
                        val app=RecruitmentDb.tx{db->
                            RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to "19"+candidate.id.toString().takeLast(9),"name" to candidate.name,"profile" to "{}","status" to "active","revision" to 1),candidate,candidate.id)
                            val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate.id,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),candidate)
                            val profile=mapOf("name" to candidate.name,"education" to "bachelor","studentType" to "campus","major" to "计算机")
                            val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate.id,"assetId" to asset,"versionNo" to 1,"profile" to RecruitmentDb.encode(profile),"resumeText" to "合成资料","confirmed" to true),candidate)
                            RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate.id,"jobId" to jobId,"jobVersionId" to JobRules.positiveId(jobVersion),"resumeVersionId" to resume,"state" to "waiting_interview","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("job" to jobs.publicDetail(mapOf("id" to jobId)),"profile" to profile,"assetId" to asset.toString(),"resumeText" to "合成资料"))),candidate)
                        }
                        if(!previewChecked){
                            val preview=Solon.context().getBean(AvailableSlotService::class.java).preview(mapOf("applicationId" to app,"interviewerId" to profileId,"from" to start.toString()+"Z","to" to start.plusDays(7).toString()+"Z"),hr,apps)
                            assertEquals(people.timeSettings(profileId),preview["interviewerAvailability"],"New manual defaults must receive the selected interviewer's settings")
                            previewChecked=true
                        }
                        return plans.offer(mapOf("applicationId" to app,"expectedRevision" to 1,"interviewerId" to profileId,"interviewerRevision" to person["revision"],"from" to start.toString()+"Z","to" to start.plusHours(6).toString()+"Z"),hr) to candidate
                    }
                    fun command(p:Map<String,Any?>)=mapOf("id" to p["id"],"expectedRevision" to p["revision"],"selections" to listOf(mapOf("startAt" to start.toString()+"Z","durationMinutes" to 30)))
                    fun confirm(p:Map<String,Any?>)=plans.confirmStaff(command(p),employee)
                    fun reject(p:Map<String,Any?>,text:String,code:Int=409,action:()->Unit={confirm(p)}) {
                        val before=plans.row(JobRules.positiveId(p["id"]))
                        val failure=assertFailsWith<ZZException>{action()}
                        assertEquals(code,failure.code);assertContains(failure.message.orEmpty(),text)
                        assertEquals(before,plans.row(JobRules.positiveId(p["id"])),"Rejected confirmation must not change proposal or consent")
                    }

                    val (plan,candidate)=proposal()
                    val (pending,secondCandidate)=proposal()
                    val (offline,_)=proposal()
                    val (revoked,_)=proposal()
                    assertEquals(people.timeSettings(profileId),plans.staffDetail(mapOf("kind" to "proposal","id" to pending["id"]),employee)["interviewerAvailability"])
                    // Saving identical preferences increments revision; it must not strand pending work.
                    preferences();assertNotEquals(plan["interviewerRevision"],person["revision"])
                    confirm(plan)
                    val confirmed=plans.row(JobRules.positiveId(plan["id"]))
                    assertEquals("awaiting_candidate",confirmed["state"])
                    assertEquals(plan["interviewerRevision"],confirmed["interviewerRevision"],"Retain the configuration version used when issuing the task")
                    reject(plan,"已被修改") // Proposal optimistic locking still rejects repeated/stale submissions.

                    val options=plans.candidateOptions(JobRules.positiveId(plan["applicationRecordId"]),candidate).single()["options"] as List<Map<String,Any?>>
                    val choose=mapOf("id" to plan["id"],"expectedRevision" to confirmed["revision"],"optionId" to options.single()["id"])
                    // All matching preferences change after issuing; none may revoke existing work.
                    preferences(mapOf("enabled" to false,"windows" to emptyList<Any>(),"weeklyLimit" to 1,"jobIds" to emptyList<Any>(),"includedRounds" to listOf(2),"excludedRounds" to listOf(1),"exceptions" to listOf(mapOf("date" to start.atZone(java.time.ZoneOffset.UTC).withZoneSameInstant(ScheduleMath.zone).toLocalDate().toString(),"start" to "00:00","end" to "24:00","available" to false,"reason" to "合成不可用日期"))))
                    val tasks=plans.tasks(employee,mapOf("pageSize" to 100))["rows"] as List<Map<String,Any?>>
                    assertTrue(tasks.map{it["id"].toString()}.containsAll(listOf(plan,pending,offline,revoked).map{it["id"].toString()}),"Stopping new matching must not hide issued tasks")
                    val pendingDetail=plans.staffDetail(mapOf("kind" to "proposal","id" to pending["id"]),employee)
                    assertEquals(pending["id"],pendingDetail["id"])
                    assertEquals(people.timeSettings(profileId),pendingDetail["interviewerAvailability"],"New defaults use current settings even when issued times remain confirmable")
                    val booked=plans.choose(choose,candidate)
                    assertEquals("confirmed",booked["state"])
                    assertEquals(plan["interviewerRevision"],plans.row(JobRules.positiveId(plan["id"]))["interviewerRevision"])
                    reject(pending,"冲突")
                    val later=command(pending)+mapOf("selections" to listOf(mapOf("startAt" to start.plusMinutes(45).toString()+"Z","durationMinutes" to 30)))
                    plans.confirmStaff(later,employee)
                    val accepted=(plans.candidateOptions(JobRules.positiveId(pending["applicationRecordId"]),secondCandidate).single()["options"] as List<Map<String,Any?>>).single()
                    assertEquals("confirmed",plans.choose(mapOf("id" to pending["id"],"expectedRevision" to 2,"optionId" to accepted["id"]),secondCandidate)["state"],"Issued tasks can finish even after the new weekly limit is reached")
                    fun register(p:Map<String,Any?>)=plans.registerConfirmation(mapOf("id" to p["id"],"expectedRevision" to p["revision"],"target" to "both","verified" to true,"selection" to mapOf("startAt" to start.plusMinutes(90).toString()+"Z","durationMinutes" to 30),"communications" to listOf("staff","candidate").associateWith{mapOf("channel" to "phone","communicatedAt" to RecruitmentDb.now().minusMinutes(1).toString()+"Z","note" to "合成测试")}),hr)
                    register(offline)
                    assertEquals("booked",plans.row(JobRules.positiveId(offline["id"]))["state"])
                    assertEquals(offline["interviewerRevision"],plans.row(JobRules.positiveId(offline["id"]))["interviewerRevision"])
                    // The new settings still prevent NEW matching, without withdrawing existing tasks.
                    val slots=Solon.context().getBean(AvailableSlotService::class.java)
                    val currentApp=apps.owned(RecruitmentDb.db(),JobRules.positiveId(revoked["applicationRecordId"]),hr)
                    assertTrue(slots.calculate(RecruitmentDb.db(),currentApp,profileId,start.plusHours(3),start.plusHours(4)).isEmpty())
                    RecruitmentDb.execute(getSysDb(),"update zz_user set status=0 where id=?",listOf(employee.id))
                    reject(revoked,"账号",action={register(revoked)})
                    RecruitmentDb.execute(getSysDb(),"update zz_user set status=1 where id=?",listOf(employee.id))
                    // Revocation affects only this synthetic employee; an old task grants no authority.
                    RecruitmentDb.execute(getSysDb(),"delete from zz_user_role where user_id=? and tenant_id=? and application_id=? and role_id=?",listOf(employee.id)+RecruitmentDb.scope+HrAccess.INTERVIEWER)
                    reject(revoked,"权限",action={register(revoked)})
                    reject(revoked,"权限")
                }
            }
        } finally {try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
    }
}
