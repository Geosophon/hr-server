package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import org.noear.solon.core.handle.UploadedFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ApplicationDedupDatabaseTest {
    @Test fun `all channels reject identical files first and checked people for a rolling year`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38132","--dubbo.protocol.port=22332","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.mail-capture.enabled=false","--hr.meeting.enabled=false","--hr.livekit.enabled=false","--hr.rtcTranscription.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val paths=java.util.concurrent.CopyOnWriteArrayList<Path>()
        try {IsolatedRecruitmentFixture().use {
            val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val root=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val apps=Solon.context().getBean(ApplicationService::class.java)
            val offline=Solon.context().getBean(OfflineResumeService::class.java)
            val assets=Solon.context().getBean(AssetService::class.java)
            val auth=Solon.context().getBean(CandidateAuth::class.java)
            val parser=Solon.context().getBean(ResumeParsingService::class.java)
            val submissions=Solon.context().getBean(ResumeUploadSubmission::class.java)
            val jobIds=(1..2).map{index->
                val job=jobs.save(mapOf("jobCode" to "PERSON_DEDUP_$index","title" to "重复投递合成岗位$index（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "仅合成测试","requirements" to "仅合成测试"),JobAccess.Actor(root.id,root.name))
                JobRules.positiveId(job["id"]).also{jobs.publish(it,1,JobAccess.Actor(root.id,root.name))}
            }
            val policy=RecruitmentDb.query("select id from hr_recruitment_policy where tenant_id=? and application_id=? and kind='privacy' and status='published' order by version_no desc limit 1",RecruitmentDb.scope).single()
            fun person(phone:String?=null,status:String="self_confirmed"):RecruitmentDb.Actor=RecruitmentDb.tx{db->
                val id=RecruitmentDb.id();val actor=RecruitmentDb.Actor(id,"同名合成候选人","candidate")
                RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to actor.name,"status" to "active","profile" to "{}","revision" to 1,"contactPhone" to phone,"contactStatus" to status),actor,id)
                RecruitmentDb.insert(db,"hr_consent",mapOf("candidateId" to id,"policyId" to JobRules.positiveId(policy["id"]),"purpose" to "recruitment","accepted" to true),actor)
                actor
            }
            fun asset(actor:RecruitmentDb.Actor,content:String=UUID.randomUUID().toString()):Long=RecruitmentDb.tx{db->
                RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to actor.id,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to content.length,"sha256" to ResumeChecksums.sha256(content.toByteArray()),"status" to "validated"),actor)
            }
            fun version(actor:RecruitmentDb.Actor,assetId:Long,phone:String?):Long=RecruitmentDb.tx{db->
                val n=RecruitmentDb.query(db,"select coalesce(max(version_no),0)+1 as n from hr_resume_version where candidate_id=?",listOf(actor.id)).single()["n"].toString().toInt()
                RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to actor.id,"assetId" to assetId,"versionNo" to n,"profile" to "{}","confirmed" to true,"contactPhone" to phone),actor)
            }
            fun request(actor:RecruitmentDb.Actor,assetId:Long,phone:String?=null,jobId:Long=jobIds[0])=mapOf("jobId" to jobId,"resumeVersionId" to version(actor,assetId,phone),"confirmed" to true,"idempotencyKey" to UUID.randomUUID().toString())
            fun history(actor:RecruitmentDb.Actor,phone:String?,at:LocalDateTime,source:String="offline",checked:Boolean=true):Long {
                val aid=asset(actor);val vid=version(actor,aid,phone)
                return RecruitmentDb.tx{db->
                    val id=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to actor.id,"jobId" to jobIds[0],"jobVersionId" to JobRules.positiveId(jobs.detail(jobIds[0])["publishedVersionId"]),"resumeVersionId" to vid,"state" to "closed","revision" to 1,"archived" to true,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("sourceType" to source,"assetId" to aid.toString(),"contactPhone" to phone,"contactConfirmed" to checked))),actor)
                    RecruitmentDb.execute(db,"update hr_application set found_time=? where id=?",listOf(at,id));id
                }
            }
            fun rejected(message:String,block:()->Any?) {
                val e=assertFailsWith<ZZException>{block()};assertEquals(409,e.code);assertEquals(message,e.message)
            }
            fun count(table:String)=RecruitmentDb.query("select count(*) as n from $table").single()["n"].toString().toInt()
            var enqueued=0
            fun online(actor:RecruitmentDb.Actor,bytes:ByteArray,jobId:Long?=null):Map<String,Any?> {
                val session=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_candidate_session",mapOf("candidateId" to actor.id,"identityProvider" to "phone_sms","tokenHash" to auth.hash(auth.secret()),"csrfHash" to auth.hash(auth.secret()),"expiresAt" to RecruitmentDb.now().plusHours(1)),actor)}
                CandidateHolder.set(CandidateHolder.Principal(actor.id,actor.name,session,"phone_sms"))
                try {
                    val input=mapOf("fileName" to "synthetic.pdf","size" to bytes.size,"purpose" to "resume")+(jobId?.let{mapOf("jobId" to it)}?:emptyMap())
                    val permit=assets.uploadTicket(input,actor)
                    val result=assets.upload(permit["ticket"].toString(),UploadedFile("application/pdf",bytes.inputStream(),"synthetic.pdf")){db,id,owner->
                        enqueued++;val pid=parser.enqueueTask(db,mapOf("assetId" to id),owner);submissions.prepare(db,id,pid,owner);pid
                    }
                    paths.add(Path.of(".local/private-assets",RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(result["id"]),"storage_key")["storageKey"].toString()))
                    return result
                }finally{CandidateHolder.clear()}
            }
            fun intake(phone:String,mail:Boolean=false):Map<String,Any?> {
                val actor=person();val aid=asset(actor)
                return RecruitmentDb.tx{db->
                if(mail)RecruitmentDb.update(db,"hr_asset",aid,mapOf("uploadContext" to RecruitmentDb.encode(mapOf("mailCapture" to mapOf("mailMessageId" to "synthetic")))),root)
                val pid=RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to actor.id,"assetId" to aid,"state" to "needs_review","revision" to 1,"attempts" to 0,"output" to "{}"),root)
                val id=RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to actor.id,"assetId" to aid,"parseId" to pid,"jobId" to jobIds[1],"source" to if(mail)"邮箱合成来源"else"线下合成来源","state" to "awaiting_review","revision" to 1,"fileName" to "synthetic.pdf","importKey" to UUID.randomUUID().toString()),root)
                mapOf("id" to id,"expectedRevision" to 1,"parseRevision" to 1,"name" to actor.name,"phone" to phone,"confirmed" to true)
                }
            }

            // Online -> offline preflight and online -> online both stop before parsing, regardless of age.
            val bytes="%PDF-1.7\nsynthetic ${UUID.randomUUID()}\n".toByteArray()
            val first=online(person(),bytes)
            RecruitmentDb.execute("update hr_asset set found_time=? where id=?",listOf(RecruitmentDb.now().minusYears(2),JobRules.positiveId(first["id"])))
            val beforePeople=count("hr_candidate");val beforeFiles=count("hr_asset");val beforeCalls=enqueued
            assertEquals(true,offline.prepare(mapOf("jobId" to jobIds[1],"source" to "另一渠道","fileName" to "renamed.pdf","size" to bytes.size,"sha256" to ResumeChecksums.sha256(bytes),"importKey" to UUID.randomUUID().toString()),root)["duplicateContent"])
            assertEquals(beforePeople,count("hr_candidate"))
            rejected(ResumeChecksums.duplicateMessage){online(person(),bytes,jobIds[1])}
            assertEquals(beforeFiles,count("hr_asset"));assertEquals(beforeCalls,enqueued)

            // Offline -> online and mailbox -> online, using retained complete assets without an application.
            for(mail in listOf(false,true)){
                val input=intake(if(mail)"13900000011"else"13900000012",mail)
                val aid=JobRules.positiveId(RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",JobRules.positiveId(input["id"]),"asset_id")["assetId"])
                val exact="%PDF-1.7\nfrom intake $aid\n".toByteArray()
                RecruitmentDb.execute("update hr_asset set sha256=? where id=?",listOf(ResumeChecksums.sha256(exact),aid))
                rejected(ResumeChecksums.duplicateMessage){online(person(),exact)}
            }

            // All sources count by checked phone, across accounts and jobs, even after closure/archival.
            val now=LocalDateTime.parse("2026-10-26T01:02:03")
            for((index,source) in listOf("wechat","offline","mail").withIndex()){
                val phone="1390000010$index";val previous=person(phone)
                val id=history(previous,phone,now.minusYears(1),source)
                val other=person(phone)
                assertTrue(ApplicationDedup.recent(RecruitmentDb.db(),other.id,"+86 $phone",now))
                assertFalse(ApplicationDedup.recent(RecruitmentDb.db(),other.id,phone,now.plusSeconds(1)))
                assertTrue(ApplicationDedup.recent(RecruitmentDb.db(),previous.id,null,now))
                RecruitmentDb.execute("update hr_application set found_time=? where id=?",listOf(RecruitmentDb.now().minusDays(1),id))
                val input=request(other,asset(other),phone,jobIds[1]);val appCount=count("hr_application")
                rejected(ApplicationDedup.personMessage){apps.apply(input,other)}
                assertEquals(appCount,count("hr_application"))
                rejected(ApplicationDedup.personMessage){offline.confirm(intake(phone,source=="mail"),root)}
                val calls=enqueued
                rejected(ApplicationDedup.personMessage){online(other,"%PDF-1.7\nnew $source ${UUID.randomUUID()}\n".toByteArray(),jobIds[1])}
                assertEquals(calls,enqueued,"Known identity must be rejected before parser enqueue")
            }
            // Same file wins over a simultaneously matching person rule; a reused asset cannot self-exclude history.
            val reused=person("13900000200");val aid=asset(reused);val input=request(reused,aid,"13900000200")
            val application=apps.apply(input,reused)
            assertEquals(true,apps.apply(input,reused)["duplicate"])
            rejected(ResumeChecksums.duplicateMessage){apps.apply(input+mapOf("idempotencyKey" to UUID.randomUUID().toString(),"jobId" to jobIds[1]),reused)}
            rejected(ApplicationDedup.personMessage){apps.apply(request(reused,asset(reused),"13900000999",jobIds[1]),reused)}
            val replacement=asset(reused);val replacementVersion=version(reused,replacement,"13900000200")
            RecruitmentDb.execute("update hr_application set resume_version_id=?,snapshot=cast(? as jsonb),found_time=?,state='closed' where id=?",listOf(replacementVersion,RecruitmentDb.encode(mapOf("assetId" to replacement.toString())),RecruitmentDb.now().minusYears(2),JobRules.positiveId(application["id"])))
            rejected(ResumeChecksums.duplicateMessage){apps.apply(input+mapOf("idempotencyKey" to UUID.randomUUID().toString(),"jobId" to jobIds[1]),reused)}

            // A fresh automatic submission is accepted once and preserves its checked contact, without self-matching.
            val automatic=person("13900000800")
            val automaticUpload=online(automatic,"%PDF-1.7\nautomatic ${UUID.randomUUID()}\n".toByteArray(),jobIds[1])
            assertEquals(true,automaticUpload["autoSubmitted"])
            val automaticId=JobRules.positiveId(automaticUpload["applicationRecordId"])
            val autoSnapshot=RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_application",automaticId,"snapshot::text as snapshot")["snapshot"])
            assertEquals("13900000800",autoSnapshot["contactPhone"]);assertEquals(true,autoSnapshot["contactConfirmed"])
            RecruitmentDb.tx{db->assertEquals(automaticId,submissions.prepare(db,JobRules.positiveId(automaticUpload["id"]),JobRules.positiveId(automaticUpload["parseId"]),automatic))}

            // Old people with different files and same-name different people may submit.
            val old=person("13900000300");history(old,"13900000300",RecruitmentDb.now().minusYears(1).minusDays(1))
            apps.apply(request(old,asset(old),"13900000300",jobIds[1]),old)
            val namesake=person("13900000400");apps.apply(request(namesake,asset(namesake),"13900000400"),namesake)
            val extracted=person();history(extracted,"13900000500",RecruitmentDb.now().minusDays(1),checked=false)
            val checked=person("13900000500");apps.apply(request(checked,asset(checked),"13900000500"),checked)
            val confirmed=intake("13900000600",true);val confirmedApp=offline.confirm(confirmed,root)
            assertEquals(true,offline.confirm(confirmed,root)["duplicate"])
            assertNotNull(confirmedApp["id"])

            // Two accounts, different files, one checked number: only one transaction can create an application.
            val racers=List(2){person("13900000700")};val raceInputs=racers.mapIndexed{i,actor->request(actor,asset(actor),"13900000700",jobIds[i])}
            val pool=Executors.newFixedThreadPool(2);val gate=CountDownLatch(1)
            try{
                val futures=racers.mapIndexed{i,actor->pool.submit<String>{gate.await();try{apps.apply(raceInputs[i],actor);"created"}catch(e:ZZException){assertEquals(ApplicationDedup.personMessage,e.message);"duplicate"}}}
                gate.countDown();assertEquals(listOf("created","duplicate"),futures.map{it.get(20,TimeUnit.SECONDS)}.sorted())
            }finally{pool.shutdownNow()}
            // Online upload and offline intake contend on the same exact-content lock.
            val raceBytes="%PDF-1.7\ncross-channel ${UUID.randomUUID()}\n".toByteArray()
            val prepared=offline.prepare(mapOf("jobId" to jobIds[0],"source" to "并发合成来源","fileName" to "synthetic.pdf","size" to raceBytes.size,"sha256" to ResumeChecksums.sha256(raceBytes),"importKey" to UUID.randomUUID().toString()),root)
            val onlineActor=person();val fileGate=CountDownLatch(1);val filePool=Executors.newFixedThreadPool(2)
            try{
                val futures=listOf(filePool.submit<String>{fileGate.await();try{online(onlineActor,raceBytes);"created"}catch(e:ZZException){assertEquals(ResumeChecksums.duplicateMessage,e.message);"duplicate"}},
                    filePool.submit<String>{fileGate.await();try{
                        val result=assets.upload(RecruitmentDb.jsonMap(prepared["permit"])["ticket"].toString(),UploadedFile("application/pdf",raceBytes.inputStream(),"synthetic.pdf"))
                        paths.add(Path.of(".local/private-assets",RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(result["id"]),"storage_key")["storageKey"].toString()));"created"
                    }catch(e:ZZException){assertEquals(ResumeChecksums.duplicateMessage,e.message);"duplicate"}})
                fileGate.countDown();assertEquals(listOf("created","duplicate"),futures.map{it.get(20,TimeUnit.SECONDS)}.sorted())
            }finally{filePool.shutdownNow()}
            // EXPLAIN is read-only; retain the actual query plan for the task's performance review.
            assertTrue(RecruitmentDb.query("explain select id from hr_asset where tenant_id=? and application_id=? and kind='resume' and status='validated' and sha256=?",RecruitmentDb.scope+ResumeChecksums.sha256(bytes)).isNotEmpty())
            assertNotNull(application["id"])
            assertEquals(0,count("hr_ai_execution"),"No duplicate attempt should create screening or recommendation work")
        }}finally{CandidateHolder.clear();paths.forEach{Files.deleteIfExists(it)};try{Solon.stopBlock()}finally{redis?.shutdown(0,5,TimeUnit.SECONDS)}}
    }
}
