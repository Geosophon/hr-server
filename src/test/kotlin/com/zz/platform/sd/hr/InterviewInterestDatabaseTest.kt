package com.zz.platform.sd.hr

import com.zz.platform.sd.core.dataset.*
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.model.*
import com.zz.platform.sd.core.tool.SessionContextHolder
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.interviewer.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Disposable business schema and synthetic users only; never sends notifications. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class InterviewInterestDatabaseTest {
    @Test fun `role scoped pool deduplicates wishes expires cycles and revalidates original tickets`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38131","--dubbo.protocol.port=22331","--solon.env=test","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.mail-capture.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.livekit.enabled=false","--hr.rtcTranscription.enabled=false","--hr.wechat.message.enabled=false"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val assets=Solon.context().getBean(AssetService::class.java)
        var isolated:IsolatedRecruitmentFixture?=null;var key:String?=null
        val identities=mutableListOf<Pair<String,Long>>()
        fun platform(table:String,row:Map<String,Any?>):Long{
            val id=RecruitmentDb.id();val values=mapOf("id" to id)+row
            RecruitmentDb.execute(getSysDb(),"insert into $table (${values.keys.joinToString()}) values (${values.keys.joinToString{"?"}})",values.values.toList());identities+=table to id;return id
        }
        fun employee(interviewer:Boolean=true,root:Boolean=false,tenant:String="zz"):RecruitmentDb.Actor{
            val now=RecruitmentDb.now();val name="面试意愿合成员工（非真人）"
            val id=platform("zz_user",mapOf("code" to "interest_it_"+UUID.randomUUID().toString().take(12),"name" to name,"status" to 1,"founder" to 0,"founder_name" to "合成验证","found_time" to now,"updater" to 0,"updater_name" to "合成验证","update_time" to now))
            platform("zz_tenant_application_user",mapOf("user_id" to id,"tenant_id" to tenant,"application_id" to "hr"))
            for(role in (if(interviewer)listOf("hr_interviewer")else emptyList())+(if(root)listOf("root")else emptyList()))platform("zz_user_role",mapOf("user_id" to id,"tenant_id" to tenant,"application_id" to "hr","role_id" to role))
            return RecruitmentDb.Actor(id,name,"employee")
        }
        fun fail(code:Int,block:()->Unit){assertEquals(code,assertFailsWith<ZZException>{block()}.code)}
        try{
            isolated=IsolatedRecruitmentFixture()
            for(statement in requireNotNull(javaClass.getResourceAsStream("/db/interview_interest_schema.sql")).bufferedReader().use{it.readText()}.lineSequence().filterNot{it.trimStart().startsWith("--")}.joinToString("\n").split(';').filter{it.isNotBlank()})RecruitmentDb.execute(statement,emptyList())
            val staff=employee(root=true);val initialHr=employee(false,root=true);val ordinary=employee(false);val second=employee();val foreign=employee(tenant="other_interest_it")
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val job=jobs.save(mapOf("jobCode" to "INTEREST_IT_${UUID.randomUUID().toString().take(8)}","title" to "面试意愿合成岗位","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "非真实招聘"),JobAccess.Actor(staff.id,staff.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(staff.id,staff.name))
            val version=JobRules.positiveId(jobs.detail(jobId)["publishedVersionId"])
            val bytes=requireNotNull(javaClass.getResourceAsStream("/hr-ai-fixtures/synthetic-resume.pdf")).use{it.readBytes()};key=assets.storeResumeFragment(bytes)
            val appId=RecruitmentDb.tx{db->
                val candidate=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "意愿合成候选人","phone" to "19"+RecruitmentDb.id().toString().takeLast(9),"status" to "active","profile" to "{}","revision" to 1),staff)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to key,"mimeType" to "application/pdf","byteSize" to bytes.size,"sha256" to "0".repeat(64),"status" to "validated"),staff)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成简历","confirmed" to true,
                    "intendedLocation" to "北京、上海", "educationLevel" to "bachelor", "school" to "合成大学甲", "educationHistory" to RecruitmentDb.encode(listOf(mapOf("school" to "合成大学甲","major" to "计算机"),mapOf("school" to "合成大学乙","major" to "数学"))), "baseInfo" to RecruitmentDb.encode(mapOf("workYears" to 5))),staff)
                RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate,"jobId" to jobId,"jobVersionId" to version,"resumeVersionId" to resume,"state" to "waiting_interview","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("assetId" to asset.toString(),"profile" to mapOf("name" to "意愿合成候选人"),"job" to mapOf("title" to "合成岗位","categoryId" to JobTestFixtures.categoryId().toString()),"resumeText" to "合成简历","internalSecret" to "must stay private"))),staff)
            }
            fun event(type:String,decision:String?=null,actor:RecruitmentDb.Actor=staff)=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_application_event",mapOf("applicationRecordId" to appId,"eventType" to type,"payload" to RecruitmentDb.encode(mapOf("decision" to decision))),actor)}
            fail(403){InterviewInterests.detail(mapOf("id" to appId),staff,assets)} // AI/no human pass cannot enter.
            event("screen_requested",actor=initialHr)
            val cycle=event("human_screen","pass")
            val input=mapOf("id" to appId,"screeningEventId" to cycle.toString())
            fun shortcut()=InterviewInterests.decorate(listOf(InterviewInterests.app(appId)),staff).single()["canSchedule"]
            assertEquals(true,shortcut())
            val arrangement=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to InterviewInterests.app(appId,db)["candidateId"]!!.toString().toLong(),"roundNo" to 1,"mode" to "human","state" to "confirmed","revision" to 1,"startAt" to RecruitmentDb.now().plusDays(1),"endAt" to RecruitmentDb.now().plusDays(1).plusMinutes(30),"expiresAt" to RecruitmentDb.now().plusHours(1)),staff)}
            assertEquals(false,shortcut())
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",arrangement,mapOf("state" to "proposed","expiresAt" to RecruitmentDb.now().minusMinutes(1)),staff)}
            assertEquals(true,shortcut(),"Expired proposed appointment must not hide a schedulable shortcut")
            val offer=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_offer",mapOf("applicationRecordId" to appId,"candidateId" to InterviewInterests.app(appId,db)["candidateId"]!!.toString().toLong(),"jobId" to jobId,"ownerId" to staff.id,"ownerName" to staff.name,"state" to "draft","revision" to 1),staff)}
            assertEquals(false,shortcut(),"A draft Offer blocks scheduling even if application state is still waiting")
            val interviewers=Solon.context().getBean(InterviewerService::class.java);val slots=Solon.context().getBean(AvailableSlotService::class.java)
            fail(409){InterviewInterests.entry(mapOf("applicationRecordId" to appId),staff,interviewers,slots)}
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_offer",offer,mapOf("state" to "revoked"),staff)}
            assertEquals(true,shortcut())
            val entry=RecruitmentDb.jsonMap(InterviewInterests.entry(mapOf("applicationRecordId" to appId),staff,interviewers,slots))
            assertEquals(appId.toString(),entry["id"].toString());assertEquals(1,entry["nextRoundNo"])

            fail(403){InterviewInterests.detail(mapOf("id" to appId),ordinary,assets)}
            fail(403){InterviewInterests.detail(mapOf("id" to appId),foreign,assets)}
            fail(400){InterviewInterests.change(input+("employeeId" to second.id),staff,true)}
            val pool=Executors.newFixedThreadPool(2)
            try{val pending=(1..2).map{pool.submit<Any>{InterviewInterests.change(input,staff,true)}};pending.forEach{it.get(20,TimeUnit.SECONDS)}}finally{pool.shutdownNow()}
            assertEquals("1",RecruitmentDb.query("select count(*) as n from hr_interview_interest").single()["n"].toString())
            fun notices()=RecruitmentDb.query("select * from hr_notification_task where event_type=? order by id",listOf(InterviewInterestNotifications.EVENT))
            fun validate(task:Map<String,Any?>)=InterviewInterestNotifications.validate(RecruitmentDb.db(),task)
            val firstNotices=notices()
            assertEquals(setOf(staff.id.toString(),initialHr.id.toString()),firstNotices.map{it["recipientId"].toString()}.toSet())
            assertEquals(2,firstNotices.size,"Concurrent duplicate expressions enqueue only one notification per HR")
            firstNotices.forEach{assertNull(validate(it))}
            val noticePayload=RecruitmentDb.jsonMap(firstNotices.first()["payload"])
            assertTrue(noticePayload["text"].toString().contains("候选人意愿合成候选人"))
            assertTrue(noticePayload["text"].toString().contains("投递职位：合成岗位"))
            assertEquals("blocked",validate(firstNotices.first()+("recipientId" to ordinary.id))?.state)
            assertEquals("blocked",validate(firstNotices.first()+("recipientId" to foreign.id))?.state)
            InterviewInterests.change(input,staff,true);assertEquals(2,notices().size)
            InterviewInterests.change(input,second,true)
            val app=InterviewInterests.app(appId)
            assertEquals(2,InterviewInterests.decorate(listOf(app),staff).single()["interestCount"])
            InterviewInterests.change(input,second,false);assertEquals(1,InterviewInterests.decorate(listOf(app),staff).single()["interestCount"])
            val withdrawnNotices=notices().drop(2)
            assertEquals(4,notices().size,"Withdrawal must not enqueue messages")
            withdrawnNotices.forEach{assertEquals("cancelled",validate(it)?.state)}
            InterviewInterests.change(input,second,true)
            assertEquals(6,notices().size,"A fresh expression after withdrawal has its own notification revision")
            notices().takeLast(2).forEach{assertNull(validate(it))}
            withdrawnNotices.forEach{assertEquals("cancelled",validate(it)?.state)}
            InterviewInterests.change(input,second,false)
            val beforeRollback=notices().size
            fail(409){RecruitmentDb.tx{db->
                val interest=RecruitmentDb.query(db,"select id,revision from hr_interview_interest where employee_id=?",listOf(second.id)).single()
                val revision=interest["revision"].toString().toInt()+1
                RecruitmentDb.update(db,"hr_interview_interest",JobRules.positiveId(interest["id"]),mapOf("interested" to true,"revision" to revision),second)
                InterviewInterestNotifications.enqueue(db,app,cycle,JobRules.positiveId(interest["id"]),revision,second)
                JobRules.fail("合成事务回滚",409)
            }}
            assertEquals(beforeRollback,notices().size)
            assertEquals(false,RecruitmentDb.query("select interested from hr_interview_interest where employee_id=?",listOf(second.id)).single()["interested"])
            val recruitment=Solon.context().getBean(RecruitmentService::class.java)
            val picker=(recruitment.selectApplications(mapOf("jobId" to jobId),staff)["rows"] as List<*>).single() as Map<*,*>
            assertEquals(1,picker["interestCount"])
            assertEquals(staff.id.toString(),((picker["interestPeople"] as List<*>).single() as Map<*,*>)["employeeId"])
            val category=JobTestFixtures.categoryId()
            val day=java.time.LocalDate.of(2035,1,1)
            fun profile(employee:RecruitmentDb.Actor,start:String)=interviewers.save(mapOf("employeeId" to employee.id,"jobIds" to listOf(jobId),"windows" to listOf(mapOf("weekday" to day.dayOfWeek.value,"start" to start,"end" to "12:00"))),staff)
            val interestedProfile=profile(staff,"10:00")
            val otherProfile=profile(second,"09:00")
            fun wishPerson()=InterviewInterests.people(mapOf("id" to appId),staff,interviewers,slots).single()
            val jobLabel="${job["title"]}（${job["jobCode"]}）"
            assertEquals(jobLabel,wishPerson()["jobNames"])
            val otherJob=JobTestFixtures.createJob(staff) // Same category, independently configured job.
            JobTestFixtures.assign(interestedProfile,otherJob)
            val changedWish=wishPerson()
            assertEquals("职位范围合成岗位（${jobs.detail(otherJob)["jobCode"]}）",changedWish["jobNames"])
            assertEquals(false,changedWish["canSelect"])
            assertEquals("未配置该职位的面试范围",changedWish["unavailableReason"])
            RecruitmentDb.execute("update hr_interviewer_job set enabled=false where interviewer_id=?",listOf(JobRules.positiveId(interestedProfile["id"])))
            assertEquals("",wishPerson()["jobNames"])
            JobTestFixtures.assign(interestedProfile,jobId)
            val applicationsService=Solon.context().getBean(ApplicationService::class.java)
            val previewInput=mapOf("applicationId" to appId,"from" to (ScheduleMath.midnight(day).toString()+"Z"),"to" to (ScheduleMath.midnight(day.plusDays(1)).toString()+"Z"))
            fun preview(extra:Map<String,Any?> = emptyMap())=slots.preview(previewInput+extra,staff,applicationsService)
            fun recommended(extra:Map<String,Any?> = emptyMap())=preview(extra)["recommendedInterviewerId"]?.toString()
            assertEquals(interestedProfile["id"].toString(),recommended(),"Wishes override an earlier opening from another interviewer")
            assertEquals(otherProfile["id"].toString(),recommended(mapOf("ignoreInterests" to true)),"Ignoring the list must restore ordinary matching")
            assertEquals(otherProfile["id"].toString(),recommended(mapOf("interviewerId" to otherProfile["id"])))
            val wishEntry=RecruitmentDb.jsonMap(InterviewInterests.entry(mapOf("applicationRecordId" to appId),staff,interviewers,slots))
            assertEquals(true,wishEntry["ignoreInterests"])
            assertEquals(true,((wishEntry["interestPeople"] as List<*>).single() as Map<*,*>)["canSelect"])
            assertEquals(jobLabel,((wishEntry["interestPeople"] as List<*>).single() as Map<*,*>)["jobNames"])
            assertEquals(false,RecruitmentDb.jsonMap(InterviewInterests.entry(mapOf("applicationRecordId" to appId,"interviewerEmployeeId" to staff.id),staff,interviewers,slots))["ignoreInterests"])
            RecruitmentDb.execute("update hr_interviewer_availability set enabled=false where interviewer_id=?",listOf(JobRules.positiveId(interestedProfile["id"])))
            assertEquals(interestedProfile["id"].toString(),recommended(),"No free range must retain the wish for manual time entry")
            assertEquals(0,preview()["total"])
            RecruitmentDb.execute("update hr_interviewer set enabled=false where id=?",listOf(JobRules.positiveId(interestedProfile["id"])))
            assertNull(recommended(),"An ineligible wish must not silently select somebody else")
            assertEquals(otherProfile["id"].toString(),recommended(mapOf("ignoreInterests" to true)))
            assertEquals("面试官已停用",(preview()["interestPeople"] as List<*>).single().let{(it as Map<*,*>)["unavailableReason"]})
            fail(409){preview(mapOf("interviewerId" to interestedProfile["id"]))}
            fail(400){preview(mapOf("ignoreInterests" to "true"))}
            val detail=RecruitmentDb.jsonMap(InterviewInterests.detail(mapOf("id" to appId),staff,assets));val snapshot=RecruitmentDb.jsonMap(detail["snapshot"])
            assertFalse(snapshot.containsKey("internalSecret"));assertEquals(true,detail["interested"])
            val assetId=JobRules.positiveId(snapshot["assetId"])
            val permit=assets.downloadTicket(assetId,staff,resumePoolId=appId)
            val listing=Solon.context().getBean(ResumePoolList::class.java)
            PlatformHolder.setTenant("zz");PlatformHolder.setApplication("hr")
            var count=0L
            fun rows(extra:Map<String,Any?> = emptyMap()):List<*> = SessionContextHolder.withSession(Session("synthetic-interest",Date(),User(code="synthetic",name=staff.name).apply{id=staff.id},listOf("root","hr_interviewer"))){
                val result=listing.execute(Context(ZZUrl("hr","qw","resumePool","search"),mutableMapOf("interviewInterest.list" to (mapOf("page" to 1,"pageSize" to 20,"requireConfig" to 1)+extra)))) as Map<*,*>
                count=((result["pagination"] as Map<*,*>)["count"] as Number).toLong()
                result["data"] as List<*>
            }
            assertEquals(1,rows().size)
            RecruitmentDb.execute("update hr_application_event set found_time='2026-10-28 04:00:00.123' where id=?",listOf(cycle))
            val displayed=RecruitmentDb.jsonMap(rows().single())
            assertEquals("本科",displayed["educationLabel"]);assertEquals("合成大学甲、合成大学乙",displayed["schools"]);assertEquals("5年",displayed["workYears"])
            val exact=listOf("2026-10-28T12:00:00.123+08:00","2026-10-28T12:00:00.123+08:00")
            assertEquals(1,rows(mapOf("education" to "bachelor","screenedTimeRange" to exact,"keyword" to "合成岗位","pageSize" to 1)).size)
            assertEquals(1L,count)
            assertEquals(0,rows(mapOf("education" to "master")).size);assertEquals(0L,count)
            assertEquals(0,rows(mapOf("screenedTimeRange" to listOf("2026-10-29T00:00:00Z",null))).size)
            assertEquals(0,rows(mapOf("screenedTimeRange" to listOf(null,"2026-10-28T04:00:00.122Z"))).size)
            assertEquals(1,rows(mapOf("education" to "","screenedTimeRange" to emptyList<String>())).size)
            fail(400){rows(mapOf("education" to "unknown"))}
            for(location in listOf("北京"," 上海 ","",null))assertEquals(1,rows(mapOf("location" to location,"education" to "bachelor","pageSize" to 1)).size)
            assertEquals(1L,count)
            for(location in listOf("深圳","北京' or 1=1 --")){assertEquals(0,rows(mapOf("location" to location)).size);assertEquals(0L,count)}
            fail(400){rows(mapOf("location" to listOf("北京")))}
            for (filter in listOf(mapOf("school" to "大学甲"), mapOf("major" to " 数学 "),
                mapOf("school" to "大学乙", "major" to "计算机", "education" to "bachelor", "pageSize" to 1),
                mapOf("school" to "", "major" to null))) {
                val row = RecruitmentDb.jsonMap(rows(filter).single())
                assertEquals(1L,count)
                assertEquals("合成大学甲、合成大学乙",row["schools"])
                assertEquals("计算机、数学",row["majors"])
            }
            for (filter in listOf(mapOf("major" to "不存在专业"),mapOf("school" to "不存在学校"),mapOf("major" to "数学' or 1=1 --"))) {
                assertTrue(rows(filter).isEmpty());assertEquals(0L,count)
            }
            fail(400){rows(mapOf("major" to listOf("数学")))}
            val applications=Solon.context().getBean(ApplicationList::class.java)
            for((location,expected) in listOf("北京" to 1," 上海 " to 1,"深圳" to 0,"北京' or 1=1 --" to 0,"" to 1,null to 1)) {
                SessionContextHolder.withSession(Session("synthetic-location",Date(),User(code="synthetic",name=staff.name).apply{id=staff.id},listOf("root","hr_interviewer"))) {
                    val result=applications.execute(Context(ZZUrl("hr","qw","applicationList","search"),mutableMapOf("recruitment.applications" to mapOf("location" to location,"keyword" to "合成岗位","state" to listOf("waiting_interview"),"page" to 1,"pageSize" to 1)))) as Map<*,*>
                    assertEquals(expected,(result["data"] as List<*>).size)
                    assertEquals(expected.toLong(),((result["pagination"] as Map<*,*>)["count"] as Number).toLong())
                }
            }
            fun stage(state:String,archived:Boolean=false) {
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",appId,mapOf("state" to state,"archived" to archived,"currentRoundNo" to 3),staff)}
            }
            for((state,label) in mapOf("waiting_interview" to "待三面安排","interview_confirming" to "三面待确认","interview_scheduled" to "三面已预约","interview_active" to "三面进行中","interview_evaluation" to "三面待评价","interview_passed" to "三面通过","decision_pending" to "待录用确认")) {
                stage(state)
                val row=RecruitmentDb.jsonMap(rows(mapOf("pageSize" to 1)).single())
                assertEquals(1L,count);assertEquals(label,row["stageLabel"])
                assertEquals(state!="decision_pending",row["canExpress"])
                val current=RecruitmentDb.jsonMap(InterviewInterests.detail(mapOf("id" to appId),staff,assets))
                assertEquals(row["stageLabel"],current["stageLabel"]);assertEquals(row["canExpress"],current["canExpress"])
            }
            fail(409){InterviewInterests.change(input,second,true)}
            val reserve=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_interview_result",mapOf("applicationRecordId" to appId,"appointmentId" to arrangement,"roundNo" to 3,"mode" to "human","sourceType" to "evaluation","sourceId" to RecruitmentDb.id(),"content" to "合成储备结论","conclusion" to "reserve","submittedAt" to RecruitmentDb.now()),staff)}
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",appId,mapOf("latestInterviewResultId" to reserve),staff)}
            val reservedRow=RecruitmentDb.jsonMap(rows().single())
            val reservedDetail=RecruitmentDb.jsonMap(InterviewInterests.detail(mapOf("id" to appId),second,assets))
            assertEquals("储备（待HR决定）",reservedRow["stageLabel"])
            assertEquals(reservedRow["stageLabel"],reservedDetail["stageLabel"])
            assertEquals(true,reservedRow["canExpress"]);assertEquals(true,reservedDetail["canExpress"])
            assertFalse(reservedRow.containsKey("latestConclusion"))
            assertEquals(false,shortcut())
            assertEquals(false,reservedDetail["interested"])
            InterviewInterests.change(input,second,true)
            assertEquals(true,RecruitmentDb.jsonMap(InterviewInterests.detail(mapOf("id" to appId),second,assets))["interested"])
            assertEquals(2,InterviewInterests.decorate(listOf(InterviewInterests.app(appId)),staff).single()["interestCount"])
            InterviewInterests.change(input,second,false)
            InterviewInterests.change(input,staff,false)
            assertEquals(false,RecruitmentDb.jsonMap(rows().single())["interested"],"Reserve wishes can still be withdrawn")
            for(state in InterviewInterestRules.excludedPoolStates) {
                stage(state)
                assertEquals(0,rows(mapOf("pageSize" to 1)).size,state);assertEquals(0L,count,state)
                fail(403){InterviewInterests.detail(mapOf("id" to appId),staff,assets)}
                fail(409){InterviewInterests.change(input,staff,true)}
            }
            stage("waiting_interview",true)
            assertEquals(0,rows().size);assertEquals(0L,count)
            fail(403){InterviewInterests.detail(mapOf("id" to appId),staff,assets)}
            stage("waiting_interview")
            InterviewInterests.change(input,staff,true)
            val offerTicket=assets.downloadTicket(assetId,staff,resumePoolId=appId)
            stage("offer_sent")
            fail(403){assets.content(offerTicket["ticket"].toString())}
            stage("interview_passed")
            val returned=RecruitmentDb.jsonMap(rows().single())
            assertEquals(true,returned["interested"],"Returning from Offer preserves the same screening cycle's wish history")
            assertEquals(true,returned["canExpress"]);assertEquals(1L,count)
            assertEquals("2",RecruitmentDb.query("select count(*) as n from hr_interview_interest").single()["n"].toString())
            event("recommended_job_selected")
            firstNotices.forEach{assertEquals("cancelled",validate(it)?.state)}
            assertEquals(0,rows().size)
            fail(403){assets.content(permit["ticket"].toString())}
            fail(409){InterviewInterests.change(input,staff,true)}
            val newCycle=event("human_screen","pass")
            assertEquals(0,InterviewInterests.decorate(listOf(InterviewInterests.app(appId)),staff).single()["interestCount"])
            fail(409){InterviewInterests.change(input,staff,true)}
            val beforeNewCycle=notices().size
            InterviewInterests.change(mapOf("id" to appId,"screeningEventId" to newCycle),staff,true)
            assertEquals(beforeNewCycle+1,notices().size,"The same initial screening HR and reviewer receive only one message")
            assertEquals(staff.id.toString(),notices().last()["recipientId"].toString())
            assertNull(validate(notices().last()))
            val fresh=assets.downloadTicket(assetId,staff,resumePoolId=appId)
            RecruitmentDb.execute(getSysDb(),"delete from zz_user_role where user_id=? and role_id='hr_interviewer'",listOf(staff.id))
            fail(403){InterviewInterests.detail(mapOf("id" to appId),staff,assets)}
            fail(403){assets.content(fresh["ticket"].toString())}
            assertEquals("cancelled",validate(notices().last())?.state,"Revoked interviewer roles invalidate unsent wishes")
            assertTrue(notices().all{it["channel"]=="wecom"&&it["recipientKind"]=="employee"})
            assertEquals(notices().size.toString(),RecruitmentDb.query("select count(*) as n from hr_notification_task").single()["n"].toString())
        }finally{
            PlatformHolder.clear()
            try{for((table,id) in identities.asReversed())RecruitmentDb.execute(getSysDb(),"delete from $table where id=?",listOf(id))}
            finally{try{key?.let(assets::discardResumeFragment)}finally{try{isolated?.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}}
        }
    }
}
