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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

/** Only synthetic applicants and a localhost model, in a disposable schema. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class EvaluationReportDatabaseTest {
    @Test fun `assigned evaluator generates durable drafts without publishing results and can regenerate`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38114","--dubbo.protocol.port=22314","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.agent-queue.scope=fixture_evaluation_report","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture()
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/v1/chat/completions"){exchange->try{
            val request=RecruitmentDb.json.readValue(exchange.requestBody,Map::class.java)
            val user=((request["messages"] as List<*>).last() as Map<*,*>)["content"].toString()
            val supplied=RecruitmentDb.jsonMap(user)
            val notes=supplied["interviewerNotes"].toString()
            val title=RecruitmentDb.jsonMap(supplied["job"])["title"].toString()
            val details=EvaluationTemplate.factors.keys.associateWith{"合成问答：能说明索引原理"}+mapOf("version" to 1,"jobResponsibilities" to "维护内部接口","suggestedLevel" to "","suggestedSalaryAmount" to null,"suggestedSalaryPeriod" to "")
            val content=RecruitmentDb.encode(mapOf("evaluation" to mapOf("recommendation" to if(title=="digitalMissing")""else if(notes.contains("储备")||title=="digitalReserve")"reserve" else "next_round","score" to if(title=="digitalMissing")null else if(notes=="invalid-output")75 else 7.5,"content" to "合成评语：$notes","evaluationDetails" to details)))
            exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
            exchange.responseBody.use{out->out.write(("data: "+RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("index" to 0,"delta" to mapOf("content" to content),"finish_reason" to null))))+"\n\ndata: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").toByteArray());out.flush()}
        }finally{exchange.close()}}
        server.start();Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
        val models=Solon.context().getBean(ModelService::class.java);val agents=Solon.context().getBean(AgentService::class.java)
        val queue=Solon.context().getBean(AgentQueueService::class.java);val reports=Solon.context().getBean(EvaluationReportService::class.java)
        val dispatch=AtomicBoolean(true);val dispatcher=Executors.newSingleThreadScheduledExecutor()
        dispatcher.scheduleWithFixedDelay({if(dispatch.get())queue.runOnce()},0,100,TimeUnit.MILLISECONDS)
        try{
            val staff=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code=?",listOf("root")).single()
            val actor=RecruitmentDb.Actor(JobRules.positiveId(staff["id"]),staff["name"].toString(),"employee")
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val category=RecruitmentDb.query("select c.id from hr_job_category c join hr_job_category p on p.id=c.parent_id where c.status='enabled' and p.status='enabled' limit 1").single()["id"]
            val job=jobs.save(mapOf("jobCode" to "REPORT_${System.currentTimeMillis()}","title" to "AI评价合成岗位（非真实）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "维护内部接口","requirements" to "SQL","categoryId" to category,"interviewDurationMinutes" to 30,"firstInterviewMode" to "human"),JobAccess.Actor(actor.id,actor.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(actor.id,actor.name))
            val version=RecruitmentDb.query("select published_version_id from hr_job where id=?",listOf(jobId)).single()["publishedVersionId"]
            val resume=mapOf("baseInfo" to mapOf("name" to "合成候选人"),"projects" to listOf(mapOf("name" to "合成索引优化项目")),"skills" to listOf("SQL"))
            val ids=RecruitmentDb.tx{db->
                val candidate=RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to "19900000114","name" to "合成候选人","status" to "active","revision" to 1,"profile" to "{}"),RecruitmentDb.system)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate,"kind" to "resume","fileName" to "synthetic.txt","storageKey" to UUID.randomUUID().toString(),"mimeType" to "text/plain","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),RecruitmentDb.system)
                val rv=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成简历","confirmed" to true),RecruitmentDb.system)
                val app=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate,"jobId" to jobId,"jobVersionId" to JobRules.positiveId(version),"resumeVersionId" to rv,"state" to "interview_scheduled","revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("job" to mapOf("title" to "AI评价合成岗位"),"resumeData" to resume))),RecruitmentDb.system)
                val interview=RecruitmentDb.insert(db,"hr_interview",mapOf("applicationRecordId" to app,"candidateId" to candidate,"mode" to "human","roundNo" to 1,"state" to "ready","questions" to RecruitmentDb.encode(listOf(mapOf("text" to "如何排查慢查询")))),RecruitmentDb.system)
                val now=RecruitmentDb.now()
                val appointment=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to app,"candidateId" to candidate,"roundNo" to 1,"mode" to "human","interviewId" to interview,"startAt" to now,"endAt" to now.plusMinutes(30),"expiresAt" to now.plusHours(1),"state" to "confirmed"),RecruitmentDb.system)
                RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to appointment,"kind" to "employee","participantId" to actor.id,"confirmed" to true),RecruitmentDb.system)
                app to appointment
            }
            val base=mapOf<String,Any?>("appointmentId" to ids.second,"expectedRevision" to 1)
            val pastedTranscript="面试官：如何排查慢查询？候选人：先查看执行计划，再检查索引。"
            val importedTranscript="# 面试转写\n面试官：如何验证优化结果？\n候选人：对比执行计划和耗时。"
            fun generate(key:String,notes:String,transcript:String=pastedTranscript)=reports.execute(base+mapOf("action" to "generate","requestKey" to key,"transcript" to transcript,"interviewerNotes" to notes),actor)
            assertEquals("idle",reports.execute(base+("action" to "latest"),actor)["state"])
            assertEquals(503,assertFailsWith<ZZException>{generate("unconfigured","下一轮核实项目")}.code)
            val model=models.save(mapOf("code" to "evaluation_fixture","name" to "本机合成模型","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "fixture","authentication" to "none"),RecruitmentDb.system)
            val mid=JobRules.positiveId(model["id"]);models.test(mapOf("id" to mid,"expectedRevision" to model["revision"]),RecruitmentDb.system)
            val agent=agents.save(mapOf("code" to "evaluation_report","name" to "合成报告生成","kind" to "report","modelIds" to listOf(mid.toString()),"prompt" to AgentContracts.prompt("report")),RecruitmentDb.system)
            agents.publish(mapOf("id" to agent["id"],"expectedRevision" to agent["revision"]),RecruitmentDb.system)
            dispatch.set(false)
            val first=generate("first","下一轮核实项目");assertEquals("queued",first["state"])
            assertEquals(first["callId"],generate("first","下一轮核实项目")["callId"])
            assertEquals(409,assertFailsWith<ZZException>{generate("first","不同意见")}.code)
            assertEquals(409,assertFailsWith<ZZException>{generate("duplicate","下一轮核实项目")}.code)
            val data=RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_agent_step_execution",JobRules.positiveId(first["callId"]),"input::text as input")["input"])
            assertEquals(resume,data["resume"]);assertEquals("如何排查慢查询",((data["questions"] as List<*>).single() as Map<*,*>)["text"])
            fun result(call:Map<String,Any?>):Map<String,Any?> {
                dispatch.set(true);val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15)
                while(System.nanoTime()<deadline){val row=reports.execute(base+mapOf("action" to "status","callId" to call["callId"]),actor);if(row["state"] !in setOf("queued","running","result_ready"))return row;Thread.sleep(100)}
                fail("Synthetic report did not complete")
            }
            assertEquals("next_round",(result(first)["evaluation"] as Map<*,*>)["recommendation"])
            assertEquals("succeeded",reports.execute(base+("action" to "latest"),actor)["state"])
            val second=generate("second","建议储备，后续核实项目",importedTranscript);assertNotEquals(first["callId"],second["callId"])
            assertEquals("reserve",(result(second)["evaluation"] as Map<*,*>)["recommendation"])
            assertEquals("failed",result(generate("invalid","invalid-output"))["state"])
            assertEquals(0,RecruitmentDb.query("select count(*) as n from hr_evaluation").single()["n"].toString().toInt())
            assertEquals(0,RecruitmentDb.query("select count(*) as n from hr_interview_result").single()["n"].toString().toInt())
            assertEquals("1",RecruitmentDb.row(RecruitmentDb.db(),"hr_application",ids.first,"revision")["revision"].toString())
            assertEquals(403,assertFailsWith<ZZException>{reports.execute(base+mapOf("action" to "status","callId" to first["callId"]),RecruitmentDb.Actor(actor.id+999,"其他人","employee"))}.code)
            dispatch.set(false);val stale=generate("stale","下一轮核实项目")
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",ids.second,mapOf("revision" to 2),RecruitmentDb.system)}
            val task=RecruitmentDb.query("select id from hr_agent_task where call_id=?",listOf(stale["callId"].toString().toLong())).single()
            assertNull(queue.claim(JobRules.positiveId(task["id"])))
            assertEquals("stale_result",reports.execute(base+mapOf("expectedRevision" to 2,"action" to "status","callId" to stale["callId"]),actor)["state"])
            val interviews=Solon.context().getBean(InterviewService::class.java)
            val worker=Solon.context().getBean(RecruitmentWorker::class.java)
            var digitalIndex=0
            fun digital(title:String):Pair<Long,Long> = RecruitmentDb.tx{db->
                val original=RecruitmentDb.row(db,"hr_application",ids.first,"candidate_id,job_id,job_version_id,resume_version_id")
                val candidate=RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to "199000002${(++digitalIndex).toString().padStart(2,'0')}","name" to "数字人合成候选人","status" to "active","revision" to 1,"profile" to "{}"),RecruitmentDb.system)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate,"kind" to "resume","fileName" to "synthetic.txt","storageKey" to UUID.randomUUID().toString(),"mimeType" to "text/plain","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),RecruitmentDb.system)
                val rv=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成简历","confirmed" to true),RecruitmentDb.system)
                val app=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate,"jobId" to JobRules.positiveId(original["jobId"]),"jobVersionId" to JobRules.positiveId(original["jobVersionId"]),"resumeVersionId" to rv,"state" to "interview_active","revision" to 1,"currentRoundNo" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("job" to mapOf("title" to title),"resumeData" to resume))),RecruitmentDb.system)
                val interview=RecruitmentDb.insert(db,"hr_interview",mapOf("applicationRecordId" to app,"candidateId" to candidate,"mode" to "digital","roundNo" to 1,"revision" to 1,"testOnly" to true,"state" to "active","questions" to RecruitmentDb.encode(listOf(mapOf("id" to "q1","text" to "如何排查慢查询")))),RecruitmentDb.system)
                val now=RecruitmentDb.now()
                val appointment=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to app,"candidateId" to candidate,"roundNo" to 1,"mode" to "digital","interviewId" to interview,"startAt" to now,"endAt" to now.plusMinutes(30),"expiresAt" to now.plusHours(1),"state" to "confirmed"),RecruitmentDb.system)
                RecruitmentDb.update(db,"hr_application",app,mapOf("currentAppointmentId" to appointment),RecruitmentDb.system)
                app to interview
            }
            fun ended(interview:Long,complete:Boolean=true):Map<String,Any?> = mapOf("interviewId" to interview,"sourceRevision" to 1,"ended" to true,"expectedSeq" to 2,"events" to listOf(mapOf("eventId" to "q1","sequence" to 1,"revision" to 1,"speaker" to "digital","text" to "如何排查慢查询","startMs" to 0,"endMs" to 1000,"final" to true),mapOf("eventId" to "a1","sequence" to 2,"revision" to 1,"speaker" to "candidate","text" to "先分析执行计划","startMs" to 1000,"endMs" to 2000,"final" to complete)))
            dispatch.set(true)
            val successful=digital("digitalReserve");val callback=ended(successful.second)
            val completed=interviews.providerEvents(callback) as Map<*,*>
            val execution=JobRules.positiveId(completed["executionId"])
            assertEquals(execution.toString(),(interviews.providerEvents(callback) as Map<*,*>)["executionId"].toString())
            val queued=RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",execution,"kind,payload::text as payload")
            assertEquals("report",queued["kind"])
            val payload=RecruitmentDb.jsonMap(queued["payload"])
            assertEquals(resume,payload["resumeData"])
            assertEquals(setOf("report"),RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(payload["agentBinding"])["versions"]).keys)
            worker.dispatchAi(execution)
            assertEquals("succeeded",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",execution,"state,error_message")["state"])
            val formal=RecruitmentDb.query("select score,conclusion from hr_interview_result where application_record_id=?",listOf(successful.first)).single()
            assertEquals(75.0,formal["score"].toString().toDouble());assertEquals("reserve",formal["conclusion"])
            val full=InterviewFlow.records(RecruitmentDb.db(),successful.first).single()
            assertEquals("reserve",full["recommendation"]);assertEquals("报告生成智能体",RecruitmentDb.jsonMap(full["evaluationDetails"])["evaluatorName"])
            val public=InterviewFlow.records(RecruitmentDb.db(),successful.first,true).single()
            assertTrue(setOf("score","content","evaluationDetails","recommendation").none{it in public})
            val missing=digital("digitalMissing")
            val missingId=JobRules.positiveId((interviews.providerEvents(ended(missing.second)) as Map<*,*>)["executionId"])
            worker.dispatchAi(missingId)
            assertEquals("needs_review",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",missingId,"state")["state"])
            assertTrue(RecruitmentDb.query("select id from hr_interview_result where application_record_id=?",listOf(missing.first)).isEmpty())
            assertEquals("interview_evaluation",RecruitmentDb.row(RecruitmentDb.db(),"hr_application",missing.first,"state")["state"])
            val incomplete=digital("digitalIncomplete")
            assertEquals(false,(interviews.providerEvents(ended(incomplete.second,false)) as Map<*,*>)["complete"])
            assertTrue(RecruitmentDb.query("select id from hr_ai_execution where interview_id=?",listOf(incomplete.second)).isEmpty())
            val changed=digital("digitalStale")
            val changedId=JobRules.positiveId((interviews.providerEvents(ended(changed.second)) as Map<*,*>)["executionId"])
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",changed.first,mapOf("revision" to 3),RecruitmentDb.system)}
            worker.dispatchAi(changedId)
            assertEquals("cancelled",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",changedId,"state")["state"])
            assertTrue(RecruitmentDb.query("select id from hr_agent_step_execution where kind in ('score','review')").isEmpty())
            // Retrying an old failed score creates a report without rewriting the historical execution.
            val retry=digital("digitalRetry")
            val retryReport=JobRules.positiveId((interviews.providerEvents(ended(retry.second)) as Map<*,*>)["executionId"])
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_ai_execution",retryReport,mapOf("kind" to "score","state" to "failed"),RecruitmentDb.system)}
            val service=Solon.context().getBean(RecruitmentService::class.java)
            val retried=service.retry(mapOf("id" to retry.second,"kind" to "score"),actor) as Map<*,*>
            val retryId=JobRules.positiveId(retried["executionId"])
            assertNotEquals(retryReport,retryId);worker.dispatchAi(retryId)
            assertEquals("succeeded",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",retryId,"state")["state"])
            assertEquals("score",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",retryReport,"kind")["kind"])
            // Historical input stays readable after submission/closure and assignment changes.
            RecruitmentDb.tx{db->
                RecruitmentDb.update(db,"hr_application",ids.first,mapOf("state" to "closed","revision" to 10),RecruitmentDb.system)
                RecruitmentDb.update(db,"hr_appointment",ids.second,mapOf("state" to "completed"),RecruitmentDb.system)
                RecruitmentDb.insert(db,"hr_evaluation",mapOf("appointmentId" to ids.second,"applicationRecordId" to ids.first,"employeeId" to actor.id,"state" to "submitted","content" to "合成正式评价"),actor)
                RecruitmentDb.execute(db,"delete from hr_appointment_participant where appointment_id=?",listOf(ids.second))
            }
            val beforeRead=RecruitmentDb.query("select id,state,update_time from hr_agent_step_execution order by id")
            val transcripts=reports.transcripts(ids.second,actor)
            assertEquals(4,transcripts.size)
            assertEquals(setOf(pastedTranscript,importedTranscript),transcripts.map{it["transcript"]}.toSet())
            assertTrue(transcripts.all{it.keys==setOf("id","interviewerName","foundTime","transcript")})
            assertTrue(transcripts.all{it["interviewerName"]==actor.name})
            assertEquals(stale["callId"].toString(),transcripts.first()["id"].toString())
            assertEquals(beforeRead,RecruitmentDb.query("select id,state,update_time from hr_agent_step_execution order by id"))
            assertEquals(403,assertFailsWith<ZZException>{reports.transcripts(ids.second,RecruitmentDb.Actor(actor.id+999,"未授权员工","employee"))}.code)
            assertEquals(403,assertFailsWith<ZZException>{reports.transcripts(ids.second,RecruitmentDb.Actor(actor.id,"候选人","candidate"))}.code)
            val otherAppointment=RecruitmentDb.query("select id from hr_appointment where application_record_id=?",listOf(successful.first)).single()
            assertTrue(reports.transcripts(JobRules.positiveId(otherAppointment["id"]),actor).isEmpty())
        }finally{
            dispatcher.shutdownNow();dispatcher.awaitTermination(10,TimeUnit.SECONDS);queue.close();server.stop(0)
            try{fixture.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
