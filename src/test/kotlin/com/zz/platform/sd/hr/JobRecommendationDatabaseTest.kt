package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class JobRecommendationDatabaseTest {
    @Test fun `manual and automatic selection replace jobs and restart screening while stale tasks cannot write`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38108","--dubbo.protocol.port=22308","--hr.worker.enabled=false","--hr.mail-capture.enabled=false","--hr.agent-queue.enabled=false","--hr.agent-queue.scope=fixture_recommend","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture()
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val requests=AtomicInteger();val unscored=java.util.concurrent.atomic.AtomicBoolean(false);val screenedJobs=java.util.concurrent.CopyOnWriteArrayList<String>()
        server.createContext("/v1/chat/completions"){exchange->try{
            val request=RecruitmentDb.json.readValue(exchange.requestBody,Map::class.java)
            val message=((request["messages"] as List<*>).last() as Map<*,*>)["content"].toString()
            val data=try{RecruitmentDb.jsonMap(message)}catch(_:Exception){emptyMap()}
            val jobs=(data["jobs"] as? List<*>)?.map{RecruitmentDb.jsonMap(it)}.orEmpty()
            val content=if(data.containsKey("job")){
                screenedJobs.add(RecruitmentDb.jsonMap(data["job"])["title"].toString())
                RecruitmentDb.encode(mapOf("report" to mapOf("recommendation" to "recommend_review","score" to 60,"summary" to "合成岗位重新初筛","strengths" to listOf("合成SQL课程项目符合岗位技能要求"),"gaps" to emptyList<String>(),"evidence" to listOf("resume","job"),"missing" to emptyList<String>(),"dimensions" to emptyMap<String,Any?>())))
            }else if(jobs.isEmpty())"connected"else{
                requests.incrementAndGet()
                assertEquals(setOf("jobs","resume"),data.keys)
                RecruitmentDb.encode(mapOf("rankings" to jobs.mapIndexed{i,job->mapOf("jobId" to job["jobId"],"score" to if(unscored.get())null else (20+i*50),"summary" to "合成职位与SQL简历比较","strengths" to listOf("SQL项目"),"gaps" to emptyList<String>(),"missing" to listOf("待核实实际经验"),"evidence" to listOf("resume","job:${job["jobId"]}"))}))
            }
            if(request["stream"]==true){
                exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
                exchange.responseBody.use{it.write(("data: "+RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("index" to 0,"delta" to mapOf("content" to content),"finish_reason" to null))))+"\n\ndata: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").toByteArray())}
            }else{
                val body=RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("finish_reason" to "stop","message" to mapOf("content" to content))))).toByteArray()
                exchange.responseHeaders.add("Content-Type","application/json");exchange.sendResponseHeaders(200,body.size.toLong());exchange.responseBody.use{it.write(body)}
            }
        }finally{exchange.close()}}
        server.start();Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
        val queue=Solon.context().getBean(AgentQueueService::class.java)
        val timer=Executors.newSingleThreadScheduledExecutor()
        timer.scheduleWithFixedDelay({try{queue.runOnce()}catch(_:Exception){}},0,100,TimeUnit.MILLISECONDS)
        try{
            val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val root=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
            val models=Solon.context().getBean(ModelService::class.java);val agents=Solon.context().getBean(AgentService::class.java)
            val service=Solon.context().getBean(RecruitmentService::class.java);val apps=Solon.context().getBean(ApplicationService::class.java);val worker=Solon.context().getBean(RecruitmentWorker::class.java)
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val ids=(1..3).map{n->val job=jobs.save(mapOf("jobCode" to "RECOMMEND_$n","title" to "职位推荐合成岗位$n（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "SQL项目","requirements" to "数据库开发"),JobAccess.Actor(root.id,root.name));val id=JobRules.positiveId(job["id"]);if(n!=3)jobs.publish(id,1,JobAccess.Actor(root.id,root.name));id}
            val appId=RecruitmentDb.tx{db->
                val candidate=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "职位推荐合成应聘者（非真人）","profile" to "{}","status" to "offline","revision" to 1),root)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),root)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成SQL课程项目","confirmed" to true),root)
                val snapshot=mapOf("job" to jobs.publicDetail(mapOf("id" to ids[0])),"resumeData" to mapOf("skills" to listOf("SQL"),"projects" to listOf(mapOf("name" to "合成SQL课程项目"))))
                RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate,"jobId" to ids[0],"jobVersionId" to JobRules.positiveId(jobs.detail(ids[0])["publishedVersionId"]),"resumeVersionId" to resume,"state" to "screening_manual","revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(snapshot)),root)
            }
            val input=mapOf("id" to appId,"expectedRevision" to 1,"jobIds" to ids.take(2).map{it.toString()},"selectionMode" to "manual")
            assertEquals(400,assertFailsWith<ZZException>{service.recommendJobs(input+("jobIds" to listOf(1,2,3,4)),root)}.code)
            assertEquals(503,assertFailsWith<ZZException>{service.recommendJobs(input,root)}.code)
            // A reserved application can transfer directly even before any agents are configured.
            val reserveJob=jobs.save(mapOf("jobCode" to "RECOMMEND_DIRECT","title" to "人工转岗前合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成职责","requirements" to "合成要求"),JobAccess.Actor(root.id,root.name))
            val reserveJobId=JobRules.positiveId(reserveJob["id"])
            jobs.publish(reserveJobId,1,JobAccess.Actor(root.id,root.name))
            val directAppId=RecruitmentDb.tx{db->
                val original=apps.managed(db,appId,root)
                RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to JobRules.positiveId(original["candidateId"]),"jobId" to reserveJobId,"jobVersionId" to JobRules.positiveId(jobs.detail(reserveJobId)["publishedVersionId"]),"resumeVersionId" to JobRules.positiveId(original["resumeVersionId"]),"state" to "decision_pending","currentRoundNo" to 3,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(RecruitmentDb.jsonMap(original["snapshot"])+("job" to jobs.publicDetail(mapOf("id" to reserveJobId))))),root)
            }
            val reserveAppointment=RecruitmentDb.tx{db->
                val app=apps.managed(db,directAppId,root,true);val start=RecruitmentDb.now().minusDays(1)
                val appointment=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to directAppId,"candidateId" to JobRules.positiveId(app["candidateId"]),"roundNo" to 3,"mode" to "human","state" to "completed","revision" to 1,"startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start),root)
                val result=RecruitmentDb.insert(db,"hr_interview_result",mapOf("applicationRecordId" to directAppId,"appointmentId" to appointment,"roundNo" to 3,"mode" to "human","sourceType" to "evaluation","sourceId" to RecruitmentDb.id(),"content" to "合成储备结论","conclusion" to "reserve","submittedAt" to RecruitmentDb.now()),root)
                RecruitmentDb.update(db,"hr_application",directAppId,mapOf("currentAppointmentId" to appointment,"latestInterviewResultId" to result),root)
                appointment
            }
            val reserved=service.detail(directAppId,root)
            assertEquals(true,RecruitmentDb.jsonMap(reserved["recommendation"])["canRecommend"])
            assertEquals(true,RecruitmentDb.jsonMap(reserved["recommendation"])["canSelect"])
            val directInput=mapOf("id" to directAppId,"expectedRevision" to 1,"jobId" to ids[1])
            assertEquals(409,assertFailsWith<ZZException>{service.selectRecommendedJob(directInput+("jobId" to ids[2]),root)}.code)
            assertEquals(409,assertFailsWith<ZZException>{service.selectRecommendedJob(directInput+("expectedRevision" to 2),root)}.code)
            assertEquals(403,assertFailsWith<ZZException>{service.selectRecommendedJob(directInput,RecruitmentDb.Actor(RecruitmentDb.id(),"合成应聘者","candidate"))}.code)
            val directSelection=RecruitmentDb.jsonMap((service.selectRecommendedJob(directInput,root) as Map<*,*>)["selection"])
            val directlySelected=service.detail(directAppId,root)
            assertEquals("direct",directSelection["source"]);assertNull(directSelection["executionId"])
            assertEquals(ids[1].toString(),directlySelected["jobId"])
            assertEquals("screening_manual",directlySelected["state"]);assertEquals("2",directlySelected["revision"].toString())
            assertEquals("1",directlySelected["currentRoundNo"].toString())
            assertNull(directlySelected["currentAppointmentId"]);assertNull(directlySelected["latestInterviewResultId"])
            assertEquals(reserved["interviewRecords"],directlySelected["interviewRecords"])
            assertEquals("completed",RecruitmentDb.row(RecruitmentDb.db(),"hr_appointment",reserveAppointment,"state")["state"])
            val directEvent=RecruitmentDb.jsonMap((directlySelected["events"] as List<*>).single())
            assertEquals(reserved["snapshot"],RecruitmentDb.jsonMap(directEvent["payload"])["previousSnapshot"])
            assertEquals("decision_pending",RecruitmentDb.jsonMap(directEvent["payload"])["previousState"])
            assertEquals(0,RecruitmentDb.query("select id from hr_ai_execution where application_record_id=? and kind='recommend'",listOf(directAppId)).size)
            assertEquals(1,RecruitmentDb.query("select id from hr_ai_execution where application_record_id=? and kind='screen'",listOf(directAppId)).size)
            assertEquals(409,assertFailsWith<ZZException>{service.selectRecommendedJob(directInput,root)}.code)
            val directScreen=JobRules.positiveId(directSelection["screenExecutionId"])
            worker.dispatchAi(directScreen)
            assertEquals("blocked",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",directScreen,"state")["state"])
            assertEquals(409,assertFailsWith<ZZException>{service.selectRecommendedJob(directInput+mapOf("expectedRevision" to 2,"jobId" to ids[0]),root)}.code,"Another active application for the same candidate and target must block direct transfer")
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",directAppId,mapOf("state" to "closed"),root)}
            val model=models.save(mapOf("code" to "recommend_fixture","name" to "合成推荐模型","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "synthetic","authentication" to "none"),RecruitmentDb.system)
            val mid=JobRules.positiveId(model["id"]);models.test(mapOf("id" to mid,"expectedRevision" to model["revision"]),RecruitmentDb.system)
            val agent=agents.save(mapOf("code" to "recommend_fixture","name" to "合成职位推荐","kind" to "recommend","modelIds" to listOf(mid.toString()),"prompt" to AgentContracts.prompt("recommend")),RecruitmentDb.system)
            agents.publish(mapOf("id" to agent["id"],"expectedRevision" to agent["revision"]),RecruitmentDb.system)
            assertEquals(409,assertFailsWith<ZZException>{service.recommendJobs(input+("jobIds" to listOf(ids[2])),root)}.code)
            assertEquals(400,assertFailsWith<ZZException>{service.recommendJobs(input+("jobIds" to listOf(ids[0],ids[0])),root)}.code)
            assertEquals(409,assertFailsWith<ZZException>{service.recommendJobs(input+("expectedRevision" to 2),root)}.code)
            assertEquals(403,assertFailsWith<ZZException>{service.recommendJobs(input,RecruitmentDb.Actor(RecruitmentDb.id(),"合成应聘者","candidate"))}.code)
            val result=service.recommendJobs(input,root) as Map<*,*>;val execution=JobRules.positiveId(result["executionId"])
            assertEquals(409,assertFailsWith<ZZException>{service.recommendJobs(input,root)}.code)
            assertEquals("1",apps.owned(RecruitmentDb.db(),appId,root)["revision"].toString())
            val before=requests.get();worker.dispatchAi(execution)
            val detail=service.detail(appId,root);val ranked=RecruitmentDb.jsonMap((detail["ai"] as List<*>).first())["report"] as Map<*,*>
            assertEquals("screening_manual",detail["state"]);assertEquals("1",detail["revision"].toString())
            assertEquals(listOf(ids[1].toString(),ids[0].toString()),(ranked["rankings"] as List<*>).map{RecruitmentDb.jsonMap(it)["jobId"]})
            assertEquals(before+1,requests.get());assertEquals(1,(detail["agentCalls"] as List<*>).size)
            assertTrue(RecruitmentDb.query("select id from hr_notification_task where application_record_id=?",listOf(appId)).isEmpty())
            val second=service.recommendJobs(input,root) as Map<*,*>
            val secondId=JobRules.positiveId(second["executionId"])
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",appId,mapOf("revision" to 2),root)}
            worker.dispatchAi(secondId)
            assertEquals("cancelled",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",secondId,"state")["state"])
            assertEquals(before+1,requests.get(),"A stale queued task must never call the model")
            val selectionInput=mapOf("id" to appId,"expectedRevision" to 2,"executionId" to execution,"jobId" to ids[1])
            assertEquals(409,assertFailsWith<ZZException>{service.selectRecommendedJob(selectionInput,root)}.code,"Stale recommendations cannot change the job")
            val third=service.recommendJobs(input+("expectedRevision" to 2),root) as Map<*,*>
            val thirdId=JobRules.positiveId(third["executionId"]);worker.dispatchAi(thirdId)
            val choose=selectionInput+mapOf("executionId" to thirdId,"jobId" to ids[0])
            assertEquals(400,assertFailsWith<ZZException>{service.selectRecommendedJob(choose+("jobId" to ids[2]),root)}.code)
            assertEquals(403,assertFailsWith<ZZException>{service.selectRecommendedJob(choose,RecruitmentDb.Actor(RecruitmentDb.id(),"合成应聘者","candidate"))}.code)
            val selected=RecruitmentDb.jsonMap((service.selectRecommendedJob(choose,root) as Map<*,*>)["selection"])
            val selectedApp=service.detail(appId,root)
            assertEquals(ids[0].toString(),selectedApp["jobId"]);assertEquals("3",selectedApp["revision"].toString())
            val selectedSnapshot=RecruitmentDb.jsonMap(selectedApp["snapshot"])
            assertEquals("职位推荐合成岗位1（非真实招聘）",RecruitmentDb.jsonMap(selectedSnapshot["job"])["title"])
            assertEquals(listOf("SQL"),RecruitmentDb.jsonMap(selectedSnapshot["resumeData"])["skills"])
            val manualEvent=(selectedApp["events"] as List<*>).map{RecruitmentDb.jsonMap(it)}.single{it["eventType"]=="recommended_job_selected"}
            val manualChange=RecruitmentDb.jsonMap(manualEvent["payload"])
            assertEquals(ids[0].toString(),manualChange["previousJobId"])
            assertEquals(ids[0].toString(),manualChange["jobId"],"Selecting the current job must also preserve history")
            assertEquals("manual",manualChange["selectionMode"])
            assertEquals(root.id.toString(),RecruitmentDb.jsonMap(manualChange["selectedBy"])["id"])
            assertEquals(root.name,RecruitmentDb.jsonMap(manualChange["selectedBy"])["name"])
            assertEquals(selected["screenExecutionId"],manualChange["screenExecutionId"])
            assertEquals(thirdId.toString(),manualChange["executionId"])
            assertEquals(selected["selectedAt"],manualChange["selectedAt"])
            assertEquals(RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(detail["snapshot"])["job"]),RecruitmentDb.jsonMap(manualChange["previousJobSnapshot"]))
            val manualScreen=JobRules.positiveId(selected["screenExecutionId"])
            assertEquals(409,assertFailsWith<ZZException>{service.selectRecommendedJob(choose,root)}.code)
            worker.dispatchAi(manualScreen)
            assertEquals("blocked",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",manualScreen,"state")["state"])
            // Publish screening as well, to verify the next call uses the replacement job.
            val screenAgent=agents.save(mapOf("code" to "screen_fixture","name" to "合成重新初筛","kind" to "screen","modelIds" to listOf(mid.toString()),"prompt" to AgentContracts.prompt("screen")),RecruitmentDb.system)
            agents.publish(mapOf("id" to screenAgent["id"],"expectedRevision" to screenAgent["revision"]),RecruitmentDb.system)
            screenedJobs.clear()
            val policyId=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_recruitment_policy",mapOf("kind" to "job","jobId" to ids[1],"status" to "published","versionNo" to 1,"snapshot" to RecruitmentDb.encode(mapOf("name" to "合成新岗位政策"))),root)}
            // Automatic selection requires an explicit request; the server now defaults to manual.
            val automatic=service.recommendJobs((input+("selectionMode" to "auto"))+("expectedRevision" to 3),root) as Map<*,*>
            val autoId=JobRules.positiveId(automatic["executionId"]);worker.dispatchAi(autoId)
            val autoReport=RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",autoId,"report::text as report")["report"])
            val autoSelection=RecruitmentDb.jsonMap(autoReport["selection"])
            assertEquals("applied",autoSelection["state"]);assertEquals("auto",autoSelection["mode"])
            val autoApp=apps.owned(RecruitmentDb.db(),appId,root)
            assertEquals(ids[1].toString(),autoApp["jobId"])
            assertEquals(policyId.toString(),autoApp["policyId"])
            assertEquals("合成新岗位政策",RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(autoApp["snapshot"])["policy"])["name"])
            assertEquals("4",apps.owned(RecruitmentDb.db(),appId,root)["revision"].toString())
            val history=(service.detail(appId,root)["events"] as List<*>).map{RecruitmentDb.jsonMap(it)}.filter{it["eventType"]=="recommended_job_selected"}
            assertEquals(2,history.size)
            assertEquals(manualChange,RecruitmentDb.jsonMap(history.first()["payload"]),"Later selections must not rewrite previous changes")
            val autoChange=RecruitmentDb.jsonMap(history.last()["payload"])
            assertEquals("auto",autoChange["selectionMode"])
            assertEquals(ids[0].toString(),autoChange["previousJobId"])
            assertEquals(ids[1].toString(),autoChange["jobId"])
            assertEquals(selectedApp["jobVersionId"],autoChange["previousJobVersionId"])
            assertEquals(autoApp["jobVersionId"],autoChange["jobVersionId"])
            assertEquals("职位推荐合成岗位1（非真实招聘）",autoChange["previousJobTitle"])
            assertEquals("职位推荐合成岗位2（非真实招聘）",autoChange["jobTitle"])
            assertEquals(RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(autoApp["snapshot"])["job"]),RecruitmentDb.jsonMap(autoChange["jobSnapshot"]))
            assertEquals("cancelled",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",manualScreen,"state")["state"])
            val autoScreen=JobRules.positiveId(autoSelection["screenExecutionId"])
            worker.dispatchAi(autoId)
            assertEquals(1,RecruitmentDb.query("select id from hr_ai_execution where application_record_id=? and kind='screen' and source_revision=4",listOf(appId)).size)
            worker.dispatchAi(autoScreen)
            assertEquals("succeeded",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",autoScreen,"state")["state"])
            assertEquals(listOf("职位推荐合成岗位2（非真实招聘）"),screenedJobs.toList())
            // A stopped target preserves the ranking and application, for manual handling.
            val unavailable=service.recommendJobs((input+("selectionMode" to "auto"))+("expectedRevision" to 4),root) as Map<*,*>
            jobs.close(ids[1],jobs.detail(ids[1])["revision"].toString().toInt(),JobAccess.Actor(root.id,root.name))
            worker.dispatchAi(JobRules.positiveId(unavailable["executionId"]))
            val unavailableReport=RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",JobRules.positiveId(unavailable["executionId"]),"state,report::text as report")["report"])
            assertEquals("manual_required",RecruitmentDb.jsonMap(unavailableReport["selection"])["state"])
            assertEquals("4",apps.owned(RecruitmentDb.db(),appId,root)["revision"].toString())
            val fallback=service.selectRecommendedJob(mapOf("id" to appId,"expectedRevision" to 4,"executionId" to unavailable["executionId"],"jobId" to ids[0]),root) as Map<*,*>
            assertEquals(ids[0].toString(),RecruitmentDb.jsonMap(fallback["selection"])["jobId"])
            worker.dispatchAi(JobRules.positiveId(RecruitmentDb.jsonMap(fallback["selection"])["screenExecutionId"]))
            // Missing scores must not cause an arbitrary automatic replacement.
            unscored.set(true)
            val noScore=service.recommendJobs(mapOf("id" to appId,"expectedRevision" to 5,"jobIds" to listOf(ids[0]),"selectionMode" to "auto"),root) as Map<*,*>
            worker.dispatchAi(JobRules.positiveId(noScore["executionId"]))
            val noScoreReport=RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",JobRules.positiveId(noScore["executionId"]),"report::text as report")["report"])
            assertEquals("manual_required",RecruitmentDb.jsonMap(noScoreReport["selection"])["state"])
            assertEquals("5",apps.owned(RecruitmentDb.db(),appId,root)["revision"].toString())
            assertEquals(3,RecruitmentDb.query("select id from hr_application_event where application_record_id=? and event_type='recommended_job_selected'",listOf(appId)).size,"Failed, stale and unscored selections must not create changes")
            service.screen(mapOf("id" to appId,"expectedRevision" to 5,"decision" to "reject","reason" to "合成原因"),root)
            val rejected=service.detail(appId,root)
            val rejectedEvents=rejected["events"] as List<*>
            val rejectedAi=rejected["ai"] as List<*>
            unscored.set(false)
            val revive=service.recommendJobs(mapOf("id" to appId,"expectedRevision" to 6,"jobIds" to listOf(ids[0]),"selectionMode" to "manual"),root) as Map<*,*>
            worker.dispatchAi(JobRules.positiveId(revive["executionId"]))
            assertEquals("closed",service.detail(appId,root)["state"],"Recommendation alone must retain the rejection")
            val revived=service.selectRecommendedJob(mapOf("id" to appId,"expectedRevision" to 6,"executionId" to revive["executionId"],"jobId" to ids[0]),root) as Map<*,*>
            val afterRevive=service.detail(appId,root)
            assertEquals("screening_manual",afterRevive["state"])
            assertEquals("7",afterRevive["revision"].toString())
            assertTrue((afterRevive["events"] as List<*>).containsAll(rejectedEvents))
            assertTrue((afterRevive["ai"] as List<*>).containsAll(rejectedAi))
            val reviveChange=RecruitmentDb.jsonMap((afterRevive["events"] as List<*>).map{RecruitmentDb.jsonMap(it)}.last()["payload"])
            assertEquals("closed",reviveChange["previousState"])
            assertEquals(rejected["snapshot"],reviveChange["previousSnapshot"])
            worker.dispatchAi(JobRules.positiveId(RecruitmentDb.jsonMap(revived["selection"])["screenExecutionId"]))
            // An interview rejection can also restart, retaining its completed interview and result.
            service.screen(mapOf("id" to appId,"expectedRevision" to 7,"decision" to "pass"),root)
            val appointmentId=RecruitmentDb.tx{db->
                val app=apps.managed(db,appId,root,true)
                val start=RecruitmentDb.now().minusDays(1)
                val appointment=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to JobRules.positiveId(app["candidateId"]),"roundNo" to 2,"mode" to "human","startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start,"state" to "completed","revision" to 1),root)
                RecruitmentDb.update(db,"hr_application",appId,mapOf("currentRoundNo" to 2,"currentAppointmentId" to appointment),root)
                val current=apps.managed(db,appId,root,true)
                InterviewFlow.publish(db,apps,current,mapOf("id" to appointment,"applicationRecordId" to appId,"roundNo" to 2,"mode" to "human"),"evaluation",RecruitmentDb.id(),"合成面试拒绝原因",40.0,"reject",root)
                appointment
            }
            val interviewRejected=service.detail(appId,root)
            val oldRecords=interviewRejected["interviewRecords"]
            val autoRevive=service.recommendJobs(mapOf("id" to appId,"expectedRevision" to interviewRejected["revision"],"jobIds" to listOf(ids[0]),"selectionMode" to "auto"),root) as Map<*,*>
            worker.dispatchAi(JobRules.positiveId(autoRevive["executionId"]))
            val restarted=service.detail(appId,root)
            assertEquals("screening_manual",restarted["state"])
            assertEquals("1",restarted["currentRoundNo"].toString())
            assertNull(restarted["currentAppointmentId"]);assertNull(restarted["latestInterviewResultId"])
            assertEquals(oldRecords,restarted["interviewRecords"])
            assertEquals("completed",RecruitmentDb.row(RecruitmentDb.db(),"hr_appointment",appointmentId,"state")["state"])
            assertFalse(ScreeningScores.arranged(RecruitmentDb.db(),appId),"Old interview records must not lock the new screening cycle")
            val restartChange=RecruitmentDb.jsonMap((restarted["events"] as List<*>).map{RecruitmentDb.jsonMap(it)}.last()["payload"])
            assertEquals(interviewRejected["latestInterviewResultId"],restartChange["previousInterviewResultId"])
            assertEquals("2",restartChange["previousRoundNo"].toString())
            assertTrue((restarted["events"] as List<*>).containsAll(interviewRejected["events"] as List<*>))
            worker.dispatchAi(JobRules.positiveId(restartChange["screenExecutionId"]))
            // Expanded stages generate manual comparisons without changing progress or sending notifications.
            for(state in listOf("waiting_first","first_manual_pending","waiting_second","waiting_interview","interview_confirming","interview_scheduled","interview_active","interview_evaluation","first_scheduled","first_active","first_evaluation","first_review","second_scheduled","second_evaluation")) {
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",appId,mapOf("state" to state),root)}
                val current=service.detail(appId,root)
                val request=mapOf("id" to appId,"expectedRevision" to current["revision"],"jobIds" to listOf(ids[0]))
                assertEquals(409,assertFailsWith<ZZException>{service.recommendJobs(request+("selectionMode" to "auto"),root)}.code)
                val noticeCount=RecruitmentDb.query("select id from hr_notification_task where application_record_id=?",listOf(appId)).size
                val comparison=service.recommendJobs(request,root) as Map<*,*>
                val taskId=JobRules.positiveId(comparison["executionId"]);worker.dispatchAi(taskId)
                val compared=service.detail(appId,root)
                assertEquals(state,compared["state"]);assertEquals(current["revision"],compared["revision"])
                assertEquals(current["snapshot"],compared["snapshot"]);assertEquals(current["events"],compared["events"])
                assertEquals(noticeCount,RecruitmentDb.query("select id from hr_notification_task where application_record_id=?",listOf(appId)).size)
                val report=RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",taskId,"report::text as report")["report"])
                assertEquals("awaiting_selection",RecruitmentDb.jsonMap(report["selection"])["state"])
                assertEquals("manual",RecruitmentDb.jsonMap(report["selection"])["mode"])
                if(state in JobRecommendationRules.interviewStates) {
                    assertEquals(false,RecruitmentDb.jsonMap(compared["recommendation"])["canSelect"])
                    assertEquals(409,assertFailsWith<ZZException>{service.selectRecommendedJob(mapOf("id" to appId,"expectedRevision" to compared["revision"],"executionId" to taskId,"jobId" to ids[0]),root)}.code)
                } else {
                    val chosen=service.selectRecommendedJob(mapOf("id" to appId,"expectedRevision" to compared["revision"],"executionId" to taskId,"jobId" to ids[0]),root) as Map<*,*>
                    val after=service.detail(appId,root)
                    assertEquals("screening_manual",after["state"]);assertEquals("1",after["currentRoundNo"].toString())
                    assertEquals(oldRecords,after["interviewRecords"])
                    val screenId=JobRules.positiveId(RecruitmentDb.jsonMap(chosen["selection"])["screenExecutionId"])
                    assertEquals(409,assertFailsWith<ZZException>{service.recommendJobs(mapOf("id" to appId,"expectedRevision" to after["revision"],"jobIds" to listOf(ids[0]),"selectionMode" to "manual"),root)}.code)
                    worker.dispatchAi(screenId)
                }
            }
            // Reserve also completes the actual recommendation agent queue and adoption path.
            RecruitmentDb.tx{db->
                val app=apps.managed(db,appId,root,true);val start=RecruitmentDb.now().minusHours(1)
                val appointment=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to JobRules.positiveId(app["candidateId"]),"roundNo" to 3,"mode" to "human","state" to "completed","revision" to 1,"startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start),root)
                val result=RecruitmentDb.insert(db,"hr_interview_result",mapOf("applicationRecordId" to appId,"appointmentId" to appointment,"roundNo" to 3,"mode" to "human","sourceType" to "evaluation","sourceId" to RecruitmentDb.id(),"content" to "合成储备结论","conclusion" to "reserve","submittedAt" to RecruitmentDb.now()),root)
                RecruitmentDb.update(db,"hr_application",appId,mapOf("state" to "decision_pending","currentRoundNo" to 3,"currentAppointmentId" to appointment,"latestInterviewResultId" to result),root)
            }
            val reserveCurrent=service.detail(appId,root)
            val reserveComparison=service.recommendJobs(mapOf("id" to appId,"expectedRevision" to reserveCurrent["revision"],"jobIds" to listOf(ids[0])),root) as Map<*,*>
            worker.dispatchAi(JobRules.positiveId(reserveComparison["executionId"]))
            assertEquals("succeeded",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",JobRules.positiveId(reserveComparison["executionId"]),"state")["state"])
            assertEquals("decision_pending",service.detail(appId,root)["state"])
            val reserveAdopted=service.selectRecommendedJob(mapOf("id" to appId,"expectedRevision" to reserveCurrent["revision"],"executionId" to reserveComparison["executionId"],"jobId" to ids[0]),root) as Map<*,*>
            worker.dispatchAi(JobRules.positiveId(RecruitmentDb.jsonMap(reserveAdopted["selection"])["screenExecutionId"]))
            assertEquals(reserveCurrent["interviewRecords"],service.detail(appId,root)["interviewRecords"])
            // Even a waiting-stage application cannot transfer while a real appointment is unfinished.
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",appId,mapOf("state" to "waiting_interview"),root)}
            val pendingAppointment=RecruitmentDb.tx{db->val app=apps.managed(db,appId,root,true);val start=RecruitmentDb.now().plusDays(1)
                RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to JobRules.positiveId(app["candidateId"]),"roundNo" to 1,"mode" to "human","startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start,"state" to "confirmed","revision" to 1),root)}
            val guarded=service.detail(appId,root)
            val compare=service.recommendJobs(mapOf("id" to appId,"expectedRevision" to guarded["revision"],"jobIds" to listOf(ids[0])),root) as Map<*,*>
            worker.dispatchAi(JobRules.positiveId(compare["executionId"]))
            val adopt=mapOf("id" to appId,"expectedRevision" to guarded["revision"],"executionId" to compare["executionId"],"jobId" to ids[0])
            assertEquals(409,assertFailsWith<ZZException>{service.selectRecommendedJob(adopt,root)}.code)
            assertEquals(409,assertFailsWith<ZZException>{service.selectRecommendedJob(adopt-"executionId",root)}.code)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",pendingAppointment,mapOf("state" to "completed"),root)}
            assertEquals(409,assertFailsWith<ZZException>{service.selectRecommendedJob(adopt,root)}.code,"An unfinished evaluation also prevents transfer")
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",pendingAppointment,mapOf("state" to "cancelled"),root)}
            // An Offer row blocks adoption even if application state still says waiting for interview.
            RecruitmentDb.tx{db->val app=apps.managed(db,appId,root,true);RecruitmentDb.insert(db,"hr_offer",mapOf("applicationRecordId" to appId,"candidateId" to JobRules.positiveId(app["candidateId"]),"jobId" to ids[0],"ownerId" to root.id,"ownerName" to root.name,"state" to "revoked","revision" to 1,"draftData" to "{}"),root)}
            assertContains(assertFailsWith<ZZException>{service.selectRecommendedJob(adopt,root)}.message.orEmpty(),"Offer")
            assertContains(assertFailsWith<ZZException>{service.selectRecommendedJob(adopt-"executionId",root)}.message.orEmpty(),"Offer")
            val finalRevision=guarded["revision"]
            for(state in listOf("withdrawn","hired","not_hired","interview_passed","decision_pending","offer_pending","offer_sent","offer_accepted","offer_declined","offer_expired","offer_revoked")){
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",appId,mapOf("state" to state),root)}
                assertEquals(409,assertFailsWith<ZZException>{service.recommendJobs(mapOf("id" to appId,"expectedRevision" to finalRevision,"jobIds" to listOf(ids[0])),root)}.code)
            }
        }finally{
            timer.shutdownNow();timer.awaitTermination(5,TimeUnit.SECONDS);server.stop(0)
            try{fixture.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
