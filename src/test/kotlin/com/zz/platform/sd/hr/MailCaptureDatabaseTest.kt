package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.config.DatasetSettingsLoader
import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.model.*
import com.zz.platform.sd.core.tool.SessionContextHolder
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.mail.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class MailCaptureDatabaseTest {
    @Test fun `mail attachments become reviewed applications only after explicit intake confirmation with dedup and tenant isolation`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        val master=Base64.getEncoder().encodeToString(ByteArray(32).also{java.security.SecureRandom().nextBytes(it)})
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38149","--dubbo.protocol.port=22349","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.mail-capture.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test","--zz.platform.sd.auth.ext-login.credential-key=$master"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture();val paths=mutableListOf<Path>()
        try{
            val ddl=javaClass.getResource("/db/mail_capture_schema.sql")!!.readText()
            RecruitmentDb.execute(ddl,emptyList());RecruitmentDb.execute(ddl,emptyList())
            val audit=RecruitmentDb.query("select table_name,count(*) as n from information_schema.columns where table_schema=current_schema() and table_name like 'hr_mail_%' and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time') group by table_name")
            assertEquals(6,audit.size);assertTrue(audit.all{it["n"].toString()=="7"})
            val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val root=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
            val connections=Solon.context().getBean(MailConnectionService::class.java);val capture=Solon.context().getBean(MailCaptureService::class.java);val bridge=Solon.context().getBean(MailIntakeBridge::class.java);val offline=Solon.context().getBean(OfflineResumeService::class.java)
            val connection=connections.save(mapOf("name" to "合成招聘邮箱","email" to "synthetic@example.test","host" to "imap.exmail.qq.com","folder" to "INBOX","ownerId" to root.id,"captureMode" to "new_only","secret" to "synthetic-client-password","rulesConfig" to MailTitleRules.defaults),root)
            assertEquals(false,connection["enabled"]);assertEquals(true,connection["configured"]);assertFalse(connection.containsKey("credentialRef"))
            val cid=JobRules.positiveId(connection["id"])
            assertEquals("synthetic-client-password",Solon.context().getBean(MailSecrets::class.java).get(MailDb.connection(cid)))
            assertEquals(409,assertFailsWith<ZZException>{connections.action("enable",mapOf("id" to cid,"expectedRevision" to connection["revision"]),root)}.code)
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val job=jobs.save(mapOf("jobCode" to "MAIL_${UUID.randomUUID().toString().take(8)}","title" to "邮箱测试研发工程师（合成）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "无真实招聘"),JobAccess.Actor(root.id,root.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(root.id,root.name))
            val bytes="%PDF-1.7\nsynthetic mail resume ${UUID.randomUUID()}\n".toByteArray()
            val key=MailFileStore.put(bytes);paths.add(MailFileStore.path(key))
            fun staged(uid:Long):Pair<Long,Long> = RecruitmentDb.tx{db->
                val id=RecruitmentDb.insert(db,"hr_mail_message",mapOf("connectionId" to cid,"scopeVersion" to 1,"uidValidity" to 123L,"uid" to uid,"subject" to "测试甲-研发工程师","titleDecision" to "resume","decision" to "resume","state" to "captured"),root)
                val part=RecruitmentDb.insert(db,"hr_mail_part",mapOf("messageId" to id,"partPath" to "2","fileName" to "synthetic.pdf","byteSize" to bytes.size.toLong(),"sha256" to MailMime.hash(bytes),"storageKey" to key,"mimeType" to "application/pdf","state" to "saved"),root)
                id to part
            }
            val(id,part)=staged(7)
            // Query the actual configured Dataset: internal date/account filters must not be
            // handed to ConditionProcessor as undeclared user-facing condition keys.
            PlatformHolder.setTenant("zz");PlatformHolder.setApplication("hr")
            try{SessionContextHolder.withSession(Session("synthetic-mail-filter",java.util.Date(),User(code="root",name=root.name).apply{this.id=root.id},listOf("root"))){
                val listing=MailCaptureListDataset().apply{
                    applicationId="hr";modelId="mailCapture";datasetId="list"
                    initialize(Solon.context().getBean(DatasetSettingsLoader::class.java).getConfig("hr","mailCapture","list"))
                }
                fun filtered(filters:Map<String,Any?>):List<String>{
                    val result=listing.execute(Context(ZZUrl("hr","qw","mailCaptureList","search"),mutableMapOf("mailCapture.list" to (mapOf("page" to 1,"pageSize" to 20)+filters)))) as Map<*,*>
                    return (result["data"] as List<*>).map{RecruitmentDb.jsonMap(it)["id"].toString()}
                }
                val bounds=mapOf("fromAt" to "2000-01-01T00:00:00+08:00","toAt" to "2099-12-31T23:59:00+08:00","connectionId" to cid)
                assertEquals(listOf(id.toString()),filtered(bounds+mapOf("subject" to "synthetic@example.test","state" to "captured")))
                assertEquals(emptyList(),filtered(bounds+mapOf("subject" to "not-present")))
                assertEquals(emptyList(),filtered(bounds+mapOf("state" to "skipped")))
                assertEquals(emptyList(),filtered(mapOf("fromAt" to "2099-01-01T00:00:00+08:00")))
                assertEquals(emptyList(),filtered(mapOf("toAt" to "2000-01-01T00:00:00+08:00")))
                assertEquals(listOf(id.toString()),filtered(emptyMap()))
            }}finally{PlatformHolder.clear()}
            assertEquals(403,assertFailsWith<ZZException>{capture.detail(id,RecruitmentDb.Actor(999999999,"无权测试员工","employee"))}.code)
            assertFalse(capture.detail(id,root).containsKey("bodyStorageKey"))
            val input=mapOf("id" to id,"expectedRevision" to 1,"groups" to listOf(mapOf("jobId" to jobId,"partIds" to listOf(part))),"excludedPartIds" to emptyList<String>(),"idempotencyKey" to "synthetic-$id")
            val transferred=bridge.transfer(input,root);assertEquals("transferred",transferred["state"])
            val group=RecruitmentDb.jsonMap((RecruitmentDb.jsonMap(transferred["transferManifest"])["groups"] as List<*>).single())
            val intakeId=JobRules.positiveId(group["offlineId"])
            val row=RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",intakeId,"asset_id,application_record_id,state,revision")
            assertEquals("awaiting_review",row["state"]);assertNull(row["applicationRecordId"])
            assertEquals(0,RecruitmentDb.query("select count(*) as n from hr_application").single()["n"].toString().toInt())
            val asset=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(row["assetId"]),"storage_key,upload_context::text as upload_context")
            paths.add(Path.of(".local/private-assets",asset["storageKey"].toString()))
            assertEquals(id.toString(),RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(asset["uploadContext"])["mailCapture"])["mailMessageId"])
            assertEquals("transferred",bridge.transfer(input,root)["state"])
            assertEquals(1,RecruitmentDb.query("select count(*) as n from hr_offline_resume").single()["n"].toString().toInt())
            val(second,secondPart)=staged(9)
            val duplicate=bridge.transfer(input+mapOf("id" to second,"groups" to listOf(mapOf("jobId" to jobId,"partIds" to listOf(secondPart))),"idempotencyKey" to "synthetic-$second"),root)
            assertEquals("duplicate",RecruitmentDb.jsonMap((RecruitmentDb.jsonMap(duplicate["transferManifest"])["groups"] as List<*>).single())["state"])
            assertEquals(1,RecruitmentDb.query("select count(*) as n from hr_offline_resume").single()["n"].toString().toInt())
            val parsing=Solon.context().getBean(ResumeParsingService::class.java)
            val parseId=parsing.enqueueOfflineUploads(JobRules.positiveId(row["assetId"])).single()
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",parseId,mapOf("state" to "needs_manual","output" to "{}"),root)}
            val current=offline.detail(intakeId,root)
            val request=mapOf("id" to intakeId,"expectedRevision" to current["revision"],"parseRevision" to RecruitmentDb.jsonMap(current["parse"])["revision"],"name" to "合成邮箱候选人","phone" to "19900000001","confirmed" to true,"resumeData" to ResumeRecord.data(null))
            val app=JobRules.positiveId(offline.confirm(request,root)["id"])
            val application=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",app,"state,snapshot::text as snapshot")
            assertEquals("screening_pending",application["state"])
            assertEquals(id.toString(),RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(application["snapshot"])["intakeMetadata"])["mailMessageId"])
            assertEquals(0,RecruitmentDb.query("select count(*) as n from hr_agent_task").single()["n"].toString().toInt())
            // Settings call history cannot bypass the collection owner's access to email content.
            val agentId=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_agent",mapOf("code" to "mail_synthetic","name" to "合成邮件分类","kind" to "mail_classify","prompt" to "synthetic","status" to "draft","revision" to 1,"versionNo" to 0),root)}
            val calls=Solon.context().getBean(com.zz.platform.sd.hr.ai.AgentCallService::class.java)
            val call=calls.start(agentId,null,"mail_classify","mail_message",id,1,prompt="private-mail-prompt",input=mapOf("bodyText" to "private-mail-content"),model=mapOf("name" to "synthetic-only"),actor=root)
            calls.finish(call,"succeeded",output=mapOf("reason" to "private-mail-output"))
            val history=RecruitmentDb.encode(calls.list(agentId))
            assertFalse(history.contains("private-mail"));assertTrue(history.contains("redacted"))
            assertFalse(RecruitmentDb.encode(calls.source("agent",agentId)).contains("private-mail"))
            // An expired connection lease cannot permanently prevent configuration repair.
            val(oldScope,oldPart)=staged(15)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_mail_message",oldScope,mapOf("state" to "pending"),root);RecruitmentDb.update(db,"hr_mail_connection",cid,mapOf("leaseToken" to "expired-synthetic-lease","leaseUntil" to RecruitmentDb.now().minusMinutes(1)),root)}
            val changed=connections.save(mapOf("id" to cid,"expectedRevision" to connection["revision"],"name" to "更新后的合成邮箱","email" to "other@example.test","host" to "imap.exmail.qq.com","folder" to "INBOX","ownerId" to root.id,"captureMode" to "new_only","rulesConfig" to MailTitleRules.defaults),root)
            assertEquals(2,changed["scopeVersion"])
            assertEquals(false,changed["configured"],"Credentials for an old account must not be sent to a new account")
            assertNull(MailDb.connection(cid)["leaseToken"])
            assertEquals("resync_required",capture.detail(oldScope,root)["state"])
            assertEquals(409,assertFailsWith<ZZException>{capture.action("retry",mapOf("id" to oldScope,"expectedRevision" to 1),root)}.code)
            // Enable captures the boundary now, before a future poll can skip newly arrived mail.
            MailImapProtocolTest.Fixture().use{wire->
                val secrets=Solon.context().getBean(MailSecrets::class.java)
                val fake=object:MailImapClient(secrets){override fun open(connection:Map<String,Any?>)=wire.open()}
                val controlled=MailConnectionService(secrets,fake)
                val draft=controlled.save(mapOf("name" to "合成起点验证","email" to "baseline@example.test","host" to "imap.exmail.qq.com","folder" to "INBOX","ownerId" to root.id,"captureMode" to "new_only"),root)
                val baselineId=JobRules.positiveId(draft["id"])
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_mail_connection",baselineId,mapOf("testedRevision" to 1),root)}
                val enabled=controlled.action("enable",mapOf("id" to baselineId,"expectedRevision" to 1),root)
                assertEquals(true,enabled["initialized"]);assertEquals("7",enabled["scanUid"].toString());assertEquals("123",enabled["uidValidity"].toString())
                assertFalse(wire.commands.any{it.contains("BODY.PEEK")||it.contains("BODYSTRUCTURE")})
            }
        }finally{try{paths.distinct().forEach{Files.deleteIfExists(it)};fixture.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}
    }
}
