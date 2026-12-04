package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.security.HrAccess
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.settings.CompanyService
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import org.noear.solon.core.handle.UploadedFile
import java.util.UUID
import java.util.concurrent.*
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class PhaseCompletionDatabaseTest {
    @Test fun `offline upload review atomic claim and scoped employees share the actual recruitment records`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val offline=Solon.context().getBean(OfflineResumeService::class.java);val jobs=Solon.context().getBean(JobRepository::class.java);val assets=Solon.context().getBean(AssetService::class.java);val apps=Solon.context().getBean(ApplicationService::class.java);val identity=Solon.context().getBean(WechatIdentity::class.java)
        val company=Solon.context().getBean(CompanyService::class.java)
        val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single();val root=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
        val staffIds=mutableListOf<Long>();val jobIds=mutableListOf<Long>();val appIds=mutableListOf<Long>();val candidateIds=mutableListOf<Long>();val offlineIds=mutableListOf<Long>();val scopeIds=mutableListOf<Long>();val companyIds=mutableListOf<Long>()
        val interviewerIds=mutableListOf<Long>();val appointmentIds=mutableListOf<Long>()
        val stamp=UUID.randomUUID().toString().take(8)
        fun employee(role:String):RecruitmentDb.Actor {
            val id=RecruitmentDb.id();val db=getSysDb();val now=RecruitmentDb.now();staffIds+=id
            RecruitmentDb.execute(db,"insert into zz_user(id,code,name,status,founder,founder_name,found_time,updater,updater_name,update_time) values(?,?,?,1,0,?,?,0,?,?)",listOf(id,"hr_synthetic_$stamp"+staffIds.size,"合成权限测试（非真人）","合成测试",now,"合成测试",now))
            RecruitmentDb.execute(db,"insert into zz_tenant_application_user(id,user_id,tenant_id,application_id) values(?,?,?,?)",listOf(RecruitmentDb.id(),id)+RecruitmentDb.scope)
            RecruitmentDb.execute(db,"insert into zz_user_role(id,user_id,tenant_id,application_id,role_id) values(?,?,?,?,?)",listOf(RecruitmentDb.id(),id)+RecruitmentDb.scope+role)
            return RecruitmentDb.Actor(id,"合成权限测试（非真人）","employee")
        }
        try {
            repeat(2){index->val job=jobs.save(mapOf("jobCode" to "COMP_${stamp}_$index","title" to "一期补齐合成岗位（非招聘）$index","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "仅验证内部招聘功能，不涉及真实候选人","requirements" to "合成资料"),JobAccess.Actor(root.id,root.name));val id=JobRules.positiveId(job["id"]);jobIds+=id;jobs.publish(id,1,JobAccess.Actor(root.id,root.name))}
            val recruiter=employee(HrAccess.RECRUITER);val admin=employee("admin");val interviewer=employee(HrAccess.INTERVIEWER)
            val scope=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_employee_scope",mapOf("employeeId" to recruiter.id,"roleId" to HrAccess.RECRUITER,"jobId" to jobIds[0],"enabled" to true,"revision" to 1),root)};scopeIds+=scope
            HrAccess.requireEmployee(recruiter);assertNull(HrAccess.jobIds(recruiter))
            HrAccess.requireEmployee(admin)
            val key=UUID.randomUUID().toString();val bytes=requireNotNull(javaClass.getResourceAsStream("/hr-ai-fixtures/synthetic-resume.pdf")).use{it.readAllBytes()}
            val input=mapOf("jobId" to jobIds[0],"source" to "合成收录来源（非真人）","importKey" to key,"fileName" to "synthetic-completion.pdf","size" to bytes.size)
            // Button-authorized intake is no longer restricted by legacy employee job scopes.
            val prepared=offline.prepare(input,recruiter);val oid=JobRules.positiveId(prepared["id"]);offlineIds+=oid
            val original=offline.detail(oid,recruiter);candidateIds+=JobRules.positiveId(original["candidateId"])
            val permit=RecruitmentDb.jsonMap(prepared["permit"]);val uploaded=assets.upload(permit["ticket"].toString(),UploadedFile("application/pdf",bytes.inputStream(),"synthetic-completion.pdf"))
            assertFailsWith<ZZException>{assets.upload(permit["ticket"].toString(),UploadedFile("application/pdf",bytes.inputStream(),"synthetic-completion.pdf"))}
            assertEquals(uploaded["id"],offline.prepare(input,recruiter)["assetId"])
            val parsed=offline.parse(mapOf("id" to oid),recruiter);val parse=RecruitmentDb.jsonMap(parsed["parse"])
            assertEquals("blocked",parse["state"],"No real parser should be required or called")
            assertTrue(RecruitmentDb.query("select id from hr_consent where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+JobRules.positiveId(original["candidateId"])).isEmpty(),"HR upload must not forge consent")
            val confirm=mapOf("id" to oid,"expectedRevision" to parsed["revision"],"name" to "合成线下候选人","phone" to "19900000001","resumeText" to "合成简历，非真实招聘资料","parseRevision" to parse["revision"],"confirmed" to true)
            val appId=JobRules.positiveId(offline.confirm(confirm,recruiter)["id"]);appIds+=appId;assertEquals(true,offline.confirm(confirm,recruiter)["duplicate"])
            com.zz.platform.sd.core.holder.PlatformHolder.setTenant(JobAccess.TENANT);com.zz.platform.sd.core.holder.PlatformHolder.setApplication("hr")
            try{com.zz.platform.sd.core.tool.SessionContextHolder.withSession(com.zz.platform.sd.core.model.Session("synthetic-scope",java.util.Date(),com.zz.platform.sd.core.model.User(code="synthetic",name=recruiter.name).apply{id=recruiter.id},listOf(HrAccess.RECRUITER))){
                val listing=ApplicationList().apply{applicationId="hr";modelId="recruitment";datasetId="applications";initialize(com.zz.platform.sd.core.dataset.DatasetConfig(table=com.zz.platform.sd.core.dataset.TableConfig("hr_application","t1"),joins=com.zz.platform.sd.core.dataset.JoinTableConfig(cols=listOf("t1.id","t1.job_id")),order=listOf("t1.id desc")))}
                val result=listing.execute(com.zz.platform.sd.core.model.Context(com.zz.platform.sd.core.model.ZZUrl("hr","qw","applicationList","search"),mutableMapOf("recruitment.applications" to mapOf("page" to 1,"pageSize" to 100)))) as Map<*,*>
                val rows=result["data"] as List<*>;assertEquals(1,rows.size);assertEquals(appId.toString(),RecruitmentDb.jsonMap(rows.single())["id"].toString())
            }}finally{com.zz.platform.sd.core.holder.PlatformHolder.clear()}
            assertEquals("screening_pending",apps.owned(RecruitmentDb.db(),appId,recruiter)["state"])
            assertEquals(appId.toString(),apps.owned(RecruitmentDb.db(),appId,admin)["id"].toString())
            assertFalse(HrAccess.hasButton(interviewer,"applicationList","detail"))
            assertNotNull(assets.downloadTicket(JobRules.positiveId(uploaded["id"]),admin)["ticket"])
            assets.downloadTicket(JobRules.positiveId(uploaded["id"]),recruiter)
            val assigned=RecruitmentDb.tx{db->
                val profile=RecruitmentDb.insert(db,"hr_interviewer",mapOf("employeeId" to interviewer.id,"employeeName" to interviewer.name,"enabled" to true,"weeklyLimit" to 3,"timezone" to "Asia/Shanghai","revision" to 1),root);interviewerIds+=profile
                val appointment=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to JobRules.positiveId(original["candidateId"]),"roundNo" to 2,"mode" to "human","interviewerId" to profile,"state" to "confirmed","revision" to 1,"startAt" to RecruitmentDb.now().plusDays(30),"endAt" to RecruitmentDb.now().plusDays(30).plusMinutes(30),"expiresAt" to RecruitmentDb.now().plusDays(30),"bufferMinutes" to 10,"meetingState" to "unprepared"),root);appointmentIds+=appointment
                RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to appointment,"kind" to "employee","participantId" to interviewer.id,"confirmed" to true),root)
                RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to appointment,"kind" to "candidate","participantId" to JobRules.positiveId(original["candidateId"]),"confirmed" to true),root)
                profile
            }
            assertEquals(appId.toString(),apps.owned(RecruitmentDb.db(),appId,interviewer)["id"])
            val staffTicket=assets.downloadTicket(JobRules.positiveId(uploaded["id"]),interviewer)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_interviewer",assigned,mapOf("enabled" to false),root)}
            assertEquals(403,assertFailsWith<ZZException>{assets.downloadTicket(JobRules.positiveId(uploaded["id"]),interviewer)}.code)
            assertEquals(403,assertFailsWith<ZZException>{assets.content(staffTicket["ticket"].toString())}.code)
            val storedNotice=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_notification_task",mapOf("applicationRecordId" to appId,"eventType" to "synthetic_notice","recipientKind" to "candidate","recipientId" to JobRules.positiveId(original["candidateId"]),"channel" to "in_app","state" to "delivered","dedupeKey" to "synthetic-claim:$stamp","payload" to "{}","availableAt" to RecruitmentDb.now()),root)}
            val pending=offline.detail(oid,recruiter)
            assertEquals(409,assertFailsWith<ZZException>{offline.code(mapOf("id" to oid,"expectedRevision" to pending["revision"]),recruiter)}.code)
            Solon.context().getBean(RecruitmentService::class.java).screen(mapOf("id" to appId,"expectedRevision" to 1,"decision" to "pass"),recruiter)
            val ready=offline.detail(oid,recruiter);val firstCode=offline.code(mapOf("id" to oid,"expectedRevision" to ready["revision"]),recruiter)
            val code=offline.code(mapOf("id" to oid,"expectedRevision" to firstCode["revision"]),recruiter)
            val cid=identity.resolve("wxSyntheticCompletion","synthetic_$stamp",null);candidateIds+=cid;val candidate=RecruitmentDb.Actor(cid,"合成微信应聘者","candidate")
            val policy=RecruitmentDb.query("select id from hr_recruitment_policy where tenant_id=? and application_id=? and kind='privacy' and status='published' order by version_no desc limit 1",RecruitmentDb.scope).first();RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_consent",mapOf("candidateId" to cid,"policyId" to JobRules.positiveId(policy["id"]),"purpose" to "recruitment","accepted" to true),candidate)}
            CandidateHolder.set(CandidateHolder.Principal(cid,candidate.name,0,"legacy_sms"))
            assertEquals(403,assertFailsWith<ZZException>{offline.claim(mapOf("phone" to "19900000001","code" to code["code"],"confirmed" to true),candidate)}.code)
            CandidateHolder.set(CandidateHolder.Principal(cid,candidate.name,0,"wechat_mp"))
            assertEquals(400,assertFailsWith<ZZException>{offline.claim(mapOf("phone" to "19900000001","code" to firstCode["code"],"confirmed" to true),candidate)}.code)
            assertEquals(400,assertFailsWith<ZZException>{offline.claim(mapOf("phone" to "19900000002","code" to code["code"],"confirmed" to true),candidate)}.code)
            assertEquals(2,RecruitmentDb.query("select attempts from hr_claim_attempt where candidate_id=?",listOf(cid)).single()["attempts"].toString().toInt(),"Invalid claims commit their rate-limit counter")
            CandidateHolder.clear()
            val pool=Executors.newFixedThreadPool(2)
            try{val futures=(1..2).map{pool.submit<Boolean>{CandidateHolder.set(CandidateHolder.Principal(cid,candidate.name,0,"wechat_mp"));try{offline.claim(mapOf("phone" to "19900000001","code" to code["code"],"confirmed" to true),candidate);true}catch(e:ZZException){assertEquals(400,e.code);false}finally{CandidateHolder.clear()}}};assertEquals(1,futures.count{it.get(30,TimeUnit.SECONDS)})}finally{pool.shutdownNow()}
            assertEquals(cid.toString(),apps.owned(RecruitmentDb.db(),appId,candidate)["candidateId"])
            assertEquals("2",apps.owned(RecruitmentDb.db(),appId,candidate)["revision"].toString(),"Identity association must preserve pinned scheduling/AI revisions")
            assertEquals(cid.toString(),RecruitmentDb.row(RecruitmentDb.db(),"hr_notification_task",storedNotice,"id,recipient_id")["recipientId"])
            assertEquals(cid.toString(),RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(uploaded["id"]),"id,candidate_id")["candidateId"])
            assertNull(RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",oid,"id,claim_hash")["claimHash"])
            val claimedContact=RecruitmentDb.row(RecruitmentDb.db(),"hr_candidate",cid,"id,name,phone,contact_phone,contact_status")
            assertEquals("合成线下候选人",claimedContact["name"]);assertEquals("19900000001",claimedContact["contactPhone"]);assertEquals("self_confirmed",claimedContact["contactStatus"]);assertNull(claimedContact["phone"],"Claim must not turn a self-reported contact into verified SMS identity")
            assertEquals(403,assertFailsWith<ZZException>{apps.owned(RecruitmentDb.db(),appId,RecruitmentDb.Actor(JobRules.positiveId(original["candidateId"]),"旧收录主体","candidate"))}.code)
            CandidateHolder.set(CandidateHolder.Principal(cid,candidate.name,0,"wechat_mp"));assets.downloadTicket(JobRules.positiveId(uploaded["id"]),candidate);CandidateHolder.clear()
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_employee_scope",scope,mapOf("enabled" to false),root)}
            assertEquals(403,assertFailsWith<ZZException>{apps.owned(RecruitmentDb.db(),appId,recruiter)}.code)
            val server=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
            val tokens=java.util.concurrent.atomic.AtomicInteger();val sends=java.util.concurrent.atomic.AtomicInteger()
            server.createContext("/cgi-bin/stable_token"){exchange->val request=RecruitmentDb.jsonMap(exchange.requestBody.readAllBytes().decodeToString());assertEquals(false,request["force_refresh"]);tokens.incrementAndGet();val body=RecruitmentDb.encode(mapOf("access_token" to "synthetic_token_do_not_use","expires_in" to 7200)).toByteArray();exchange.responseHeaders.add("Content-Type","application/json");exchange.sendResponseHeaders(200,body.size.toLong());exchange.responseBody.use{it.write(body)};exchange.close()}
            server.createContext("/cgi-bin/message/template/send"){exchange->val request=RecruitmentDb.jsonMap(exchange.requestBody.readAllBytes().decodeToString());assertEquals("synthetic_$stamp",request["touser"]);assertEquals("123456789",request["client_msg_id"]);assertTrue(request["url"].toString().endsWith("/applications/$appId"));val number=sends.incrementAndGet();val body=if(number==1)RecruitmentDb.encode(mapOf("errcode" to 0,"msgid" to 12345)).toByteArray()else "malformed result".toByteArray();exchange.responseHeaders.add("Content-Type","application/json");exchange.sendResponseHeaders(200,body.size.toLong());exchange.responseBody.use{it.write(body)};exchange.close()};server.start()
            try{
                Solon.cfg().put("hr.wechat.message.enabled","true");Solon.cfg().put("hr.wechat.message.test-base-url","http://127.0.0.1:${server.address.port}");Solon.cfg().put("hr.wechat.message.templates-json",RecruitmentDb.encode(mapOf("default" to mapOf("templateId" to "synthetic_template_id","fields" to mapOf("thing1" to "title","character_string2" to "reference")))))
                val notice=Solon.context().getBean(WechatNotification::class.java);val task=mapOf("id" to "123456789","recipientId" to cid.toString(),"applicationRecordId" to appId.toString(),"eventType" to "synthetic_event","payload" to RecruitmentDb.encode(mapOf("title" to "合成通知测试")))
                assertEquals("accepted",notice.deliver(task,PlatformWechat.Account("wxSyntheticCompletion","synthetic-unused-secret"),"https://synthetic.invalid").state);assertEquals("unknown",notice.deliver(task,PlatformWechat.Account("wxSyntheticCompletion","synthetic-unused-secret"),"https://synthetic.invalid").state);assertEquals(1,tokens.get());assertEquals(2,sends.get())
            }finally{server.stop(0);Solon.cfg().put("hr.wechat.message.enabled","false")}
            // Publishing fixture must not replace an existing company introduction.
            assertNull(company.current(),"Do not overwrite already published real company content")
            val draft=company.save(mapOf("name" to "合成公司介绍（非真实）","content" to "<script>alert('synthetic')</script>","summary" to "只检查纯文字和版本"),root);companyIds+=JobRules.positiveId(draft["id"])
            assertNull(company.current());company.publish(mapOf("id" to draft["id"],"expectedRevision" to 1),root)
            assertEquals("<script>alert('synthetic')</script>",company.current()?.get("content"))
            assertEquals(409,assertFailsWith<ZZException>{company.save(mapOf("id" to draft["id"],"expectedRevision" to 2,"name" to "变更","content" to "覆盖"),root)}.code)
            company.publish(mapOf("id" to draft["id"],"expectedRevision" to 2),root,true);assertNull(company.current())
        } finally {
            CandidateHolder.clear()
            try{RecruitmentDb.tx{db->
                appointmentIds.forEach{id->RecruitmentDb.update(db,"hr_appointment",id,mapOf("state" to "cancelled"),root)}
                interviewerIds.forEach{id->RecruitmentDb.update(db,"hr_interviewer",id,mapOf("enabled" to false),root)}
                appIds.forEach{id->RecruitmentDb.update(db,"hr_application",id,mapOf("state" to "closed"),root)}
                offlineIds.forEach{id->RecruitmentDb.update(db,"hr_offline_resume",id,mapOf("claimHash" to null,"state" to "closed"),root)}
                candidateIds.forEach{id->RecruitmentDb.update(db,"hr_candidate",id,mapOf("status" to "archived"),root)}
                scopeIds.forEach{id->RecruitmentDb.update(db,"hr_employee_scope",id,mapOf("enabled" to false),root)}
                companyIds.forEach{id->RecruitmentDb.update(db,"hr_company_profile",id,mapOf("status" to "withdrawn"),root)}
                jobIds.forEach{id->RecruitmentDb.execute(db,"update hr_job set status='closed' where id=?",listOf(id))}
            };staffIds.forEach{id->RecruitmentDb.execute(getSysDb(),"update zz_user set status=0 where id=?",listOf(id))}}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
