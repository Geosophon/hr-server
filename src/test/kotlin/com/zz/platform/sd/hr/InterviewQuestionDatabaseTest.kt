package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.interviewer.*
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class InterviewQuestionDatabaseTest {
    @Test fun `streamed preparation survives booking and confirms a job attributed bank atomically`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38124","--dubbo.protocol.port=22324","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test","--hr.interviewer.allow-root-fixture=true"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture()
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val received=CopyOnWriteArrayList<Map<String,Any?>>()
        server.createContext("/v1/chat/completions"){exchange->try{
            val request=RecruitmentDb.json.readValue(exchange.requestBody,Map::class.java)
            val text=((request["messages"] as List<*>).last() as Map<*,*>)["content"].toString()
            val data=try{RecruitmentDb.jsonMap(text)}catch(_:Exception){emptyMap()}
            val content=if(data.containsKey("job")){
                received.add(data)
                val count=data["count"]?.toString()?.toInt()?:2
                RecruitmentDb.encode(mapOf("questions" to (1..count).map{mapOf("text" to "合成数据库题$it","reference" to "检查执行计划并核实项目证据$it","dimension" to "professional","seconds" to 120,"followupLimit" to 1)}))
            }else "connected"
            if(request["stream"]==true){
                exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
                exchange.responseBody.use{out->
                    for(chunk in content.chunked(70)){out.write(("data: "+RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("index" to 0,"delta" to mapOf("content" to chunk),"finish_reason" to null))))+"\n\n").toByteArray());out.flush()}
                    out.write("data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n".toByteArray())
                }
            }else{val bytes=RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("finish_reason" to "stop","message" to mapOf("content" to content))))).toByteArray();exchange.responseHeaders.add("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.size.toLong());exchange.responseBody.use{it.write(bytes)}}
        }finally{exchange.close()}}
        server.start();Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
        val timer=Executors.newSingleThreadScheduledExecutor();val queue=Solon.context().getBean(AgentQueueService::class.java)
        val queueErrors=CopyOnWriteArrayList<Exception>()
        timer.scheduleWithFixedDelay({try{queue.runOnce()}catch(e:Exception){queueErrors.add(e)}},0,100,TimeUnit.MILLISECONDS)
        try {
            // Feature DDL is applied only after routing into the disposable schema, never the shared hr schema.
            val ddl=requireNotNull(javaClass.getResourceAsStream("/db/interview_question_schema.sql")).bufferedReader().use{it.readText()}
            RecruitmentDb.tx{db->ddl.split(';').filter{it.isNotBlank()}.forEach{RecruitmentDb.execute(db,it,emptyList())}}
            val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val root=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
            val jobs=Solon.context().getBean(JobRepository::class.java);val people=Solon.context().getBean(InterviewerService::class.java)
            val plans=Solon.context().getBean(ProposalService::class.java);val apps=Solon.context().getBean(ApplicationService::class.java)
            val questions=Solon.context().getBean(InterviewQuestionService::class.java)
            val category=RecruitmentDb.query("select c.id,c.parent_id from hr_job_category c join hr_job_category p on p.id=c.parent_id where c.tenant_id=? and c.application_id=? and c.status='enabled' and p.status='enabled' order by c.id limit 1",RecruitmentDb.scope).single()
            var person=people.save(mapOf("employeeId" to root.id,"enabled" to true,"weeklyLimit" to 30,"jobIds" to emptyList<Any>(),"windows" to (1..7).map{mapOf("weekday" to it,"start" to "09:00","end" to "18:00")},"exceptions" to emptyList<Any>()),root)
            val job=jobs.save(mapOf("jobCode" to "QUESTION_FIXTURE","title" to "备题合成研发岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成职责","requirements" to "SQL及接口开发","categoryId" to category["id"],"interviewDurationMinutes" to 30,"firstInterviewMode" to "human"),JobAccess.Actor(root.id,root.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(root.id,root.name))
            person=JobTestFixtures.assign(person,JobRules.positiveId(job["id"]))
            val resumeData=mapOf("skills" to listOf("SQL","Kotlin"),"projects" to listOf(mapOf("name" to "完整合成项目","description" to "完整项目内容不可只传摘要")))
            var candidateId=0L
            val appId=RecruitmentDb.tx{db->
                candidateId=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成应聘者","profile" to "{}","status" to "offline","revision" to 1),root)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidateId,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),root)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidateId,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "完整合成简历原文","confirmed" to true),root)
                val snapshot=mapOf("job" to jobs.publicDetail(mapOf("id" to jobId)),"profile" to mapOf("name" to "合成应聘者"),"resumeData" to resumeData,"resumeText" to "完整合成简历原文","assetId" to asset.toString(),"policy" to mapOf("rubric" to mapOf("professional" to 100)))
                RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidateId,"jobId" to jobId,"jobVersionId" to JobRules.positiveId(jobs.detail(jobId)["publishedVersionId"]),"resumeVersionId" to resume,"state" to "waiting_interview","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(snapshot)),root)
            }
            val begin=ScheduleMath.midnight(ScheduleMath.week(RecruitmentDb.now()).plusDays(28)).plusHours(10)
            val plan=plans.offer(mapOf("applicationId" to appId,"expectedRevision" to apps.owned(RecruitmentDb.db(),appId,root)["revision"],"interviewerId" to person["id"],"interviewerRevision" to person["revision"],"from" to begin.toString()+"Z","to" to begin.plusDays(1).toString()+"Z"),root)
            val task=mapOf("kind" to "proposal","id" to plan["id"])
            fun workspace()=questions.execute("workspace",task,root)
            val empty=workspace();assertEquals(true,empty["editable"])
            assertEquals(403,assertFailsWith<ZZException>{questions.execute("workspace",task,root.copy(id=root.id+999))}.code)
            val models=Solon.context().getBean(ModelService::class.java);val agents=Solon.context().getBean(AgentService::class.java)
            val model=models.save(mapOf("code" to "questions_fixture","name" to "合成出题模型","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "synthetic","authentication" to "none"),RecruitmentDb.system)
            models.test(mapOf("id" to model["id"],"expectedRevision" to model["revision"]),RecruitmentDb.system)
            val agent=agents.save(mapOf("code" to "questions_fixture","name" to "合成出题智能体","kind" to "questions","modelIds" to listOf(model["id"]),"prompt" to AgentContracts.prompt("questions")),RecruitmentDb.system)
            agents.publish(mapOf("id" to agent["id"],"expectedRevision" to agent["revision"]),RecruitmentDb.system)
            val config=mapOf("count" to 2,"difficulty" to "hard","requirements" to "核实SQL项目经历")
            fun generate(key:String):Map<String,Any?> {
                val before=workspace()
                val input=task+mapOf("expectedDraftRevision" to before["draftRevision"],"requestKey" to key,"config" to config)
                val progress=questions.execute("generate",input,root)
                assertEquals(progress["callId"],questions.execute("generate",input,root)["callId"])
                val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(30)
                var status=progress
                while(status["state"] in InterviewQuestionService.active && System.nanoTime()<until){Thread.sleep(100);status=questions.execute("status",task+("callId" to progress["callId"]),root)}
                assertEquals("succeeded",status["state"],status["errorMessage"].toString())
                return workspace()
            }
            val first=generate("first")
            val input=received.last{it["resultContract"]=="human-questions-v1"}
            assertEquals(resumeData,RecruitmentDb.jsonMap(input["resume"]));assertEquals("完整合成简历原文",input["resumeText"]);assertEquals(30,input["durationMinutes"]);assertEquals(config["requirements"],input["requirements"])
            val firstData=RecruitmentDb.jsonMap(first["data"])
            val candidates=InterviewQuestionRules.rows(firstData["candidates"])
            val edited=candidates[0]+mapOf("reference" to "人工调整后的参考答案","job" to mapOf("id" to "wrong"))
            val saved=questions.execute("saveDraft",task+mapOf("expectedDraftRevision" to first["draftRevision"],"data" to (firstData+mapOf("basket" to listOf(edited)))),root)
            assertEquals(jobId.toString(),RecruitmentDb.jsonMap(InterviewQuestionRules.rows(RecruitmentDb.jsonMap(saved["data"])["basket"])[0]["job"])["id"])
            val second=generate("second")
            assertEquals("人工调整后的参考答案",InterviewQuestionRules.rows(RecruitmentDb.jsonMap(second["data"])["basket"])[0]["reference"])
            val feed=questions.feed(JobRules.positiveId(second["draftId"]),root)
            assertTrue(InterviewQuestionRules.rows(feed["calls"]).any{InterviewQuestionRules.rows(it["streamEvents"]).any{frame->frame["type"]=="content"}})
            assertEquals(403,assertFailsWith<ZZException>{questions.feed(JobRules.positiveId(second["draftId"]),root.copy(id=root.id+999))}.code)
            val confirmation=task+mapOf("requestKey" to "confirm","expectedRevision" to second["revision"],"expectedDraftRevision" to second["draftRevision"],"selectedIds" to listOf(edited["id"]))
            var confirmed=questions.execute("confirm",confirmation,root)
            assertEquals(confirmed,questions.execute("confirm",confirmation,root))
            assertEquals(1,RecruitmentDb.query("select count(*)::int as n from hr_interview_question_bank").single()["n"])
            assertEquals(409,assertFailsWith<ZZException>{questions.execute("confirm",confirmation+("requestKey" to "conflict"),root)}.code)
            val bank=Solon.context().getBean(InterviewQuestionBankDataset::class.java)
            val page=bank.query(mapOf("jobId" to jobId.toString(),"keyword" to "人工调整后的参考答案","difficulty" to "hard","dimension" to "professional","pageSize" to 1))
            assertEquals("1",page["total"].toString());assertEquals(jobId.toString(),RecruitmentDb.jsonMap(InterviewQuestionRules.rows(page["rows"])[0]["job"])["id"])
            assertTrue(InterviewQuestionRules.rows(bank.query(mapOf("page" to 2,"pageSize" to 1))["rows"]).isEmpty())
            assertEquals("0",bank.query(mapOf("jobId" to (jobId+1).toString()))["total"].toString())
            confirmed=questions.execute("confirm",confirmation+mapOf("requestKey" to "same-content","expectedRevision" to confirmed["revision"]),root)
            assertEquals(1,RecruitmentDb.query("select count(*)::int as n from hr_interview_question_bank").single()["n"])
            // Fail the second bank insert after the first insert to verify the entire confirmation rolls back.
            val latest=workspace();val data=RecruitmentDb.jsonMap(latest["data"])
            val another=InterviewQuestionRules.rows(data["candidates"])[1]+("reference" to "synthetic rejected answer")
            val basket=InterviewQuestionRules.rows(data["basket"]).map{it+("reference" to "另一个人工答案")}+another
            val changed=questions.execute("saveDraft",task+mapOf("expectedDraftRevision" to latest["draftRevision"],"data" to (data+("basket" to basket))),root)
            RecruitmentDb.execute("alter table hr_interview_question_bank add constraint synthetic_question_failure check(reference<>'synthetic rejected answer')",emptyList())
            assertEquals(500,assertFailsWith<ZZException>{questions.execute("confirm",task+mapOf("requestKey" to "rollback","expectedRevision" to changed["revision"],"expectedDraftRevision" to changed["draftRevision"],"selectedIds" to basket.map{it["id"]}),root)}.code)
            RecruitmentDb.execute("alter table hr_interview_question_bank drop constraint synthetic_question_failure",emptyList())
            assertEquals(1,RecruitmentDb.query("select count(*)::int as n from hr_interview_question_bank").single()["n"])
            assertEquals(2,RecruitmentDb.query("select count(*)::int as n from hr_interview_question_revision").single()["n"])
            plans.confirmStaff(mapOf("id" to plan["id"],"expectedRevision" to plans.row(JobRules.positiveId(plan["id"]))["revision"],"selections" to listOf(mapOf("startAt" to begin.toString()+"Z","durationMinutes" to 30))),root)
            val option=RecruitmentDb.query("select id from hr_schedule_option where proposal_id=? and staff_state='accepted'",listOf(JobRules.positiveId(plan["id"]))).single()["id"]
            val booking=plans.choose(mapOf("id" to plan["id"],"expectedRevision" to plans.row(JobRules.positiveId(plan["id"]))["revision"],"optionId" to option),RecruitmentDb.Actor(candidateId,"合成应聘者","candidate"))
            val appointment=mapOf("kind" to "appointment","id" to booking["appointmentId"])
            val after=questions.execute("workspace",appointment,root)
            assertEquals(second["workspaceId"],after["workspaceId"]);assertEquals(confirmed["questions"],after["questions"])
            assertEquals(confirmed["questions"],InterviewQuestionService.confirmed(RecruitmentDb.db(),JobRules.positiveId(booking["appointmentId"])))
            val newJob=jobs.save(mapOf("jobCode" to "QUESTION_NEW_JOB","title" to "换岗后的合成职位","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成职责","requirements" to "合成新能力要求","categoryId" to category["id"]),JobAccess.Actor(root.id,root.name))
            val newJobId=JobRules.positiveId(newJob["id"]);jobs.publish(newJobId,1,JobAccess.Actor(root.id,root.name))
            RecruitmentDb.tx{db->val app=apps.owned(db,appId,root);RecruitmentDb.update(db,"hr_application",appId,mapOf("jobId" to newJobId,"jobVersionId" to JobRules.positiveId(jobs.detail(newJobId)["publishedVersionId"]),"snapshot" to RecruitmentDb.encode(RecruitmentDb.jsonMap(app["snapshot"])+("job" to jobs.publicDetail(mapOf("id" to newJobId))))),root)}
            val historical=questions.execute("workspace",appointment,root)
            assertEquals(false,historical["editable"]);assertEquals(confirmed["questions"],historical["questions"]);assertEquals(jobId.toString(),RecruitmentDb.jsonMap(historical["job"])["id"])
            assertEquals(409,assertFailsWith<ZZException>{questions.execute("generate",appointment+mapOf("expectedDraftRevision" to historical["draftRevision"],"requestKey" to "new-job-old-task","config" to config),root)}.code)
            assertTrue(queueErrors.isEmpty(),queueErrors.map{it.javaClass.simpleName}.toString())
        } finally {
            timer.shutdownNow();timer.awaitTermination(10,TimeUnit.SECONDS);server.stop(0)
            try{fixture.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
