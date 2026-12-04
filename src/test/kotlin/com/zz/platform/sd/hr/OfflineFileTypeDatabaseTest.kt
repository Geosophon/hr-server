package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfflineFileTypeDatabaseTest {
    @Test fun `file types combine with state keyword and pagination using original filenames`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38102","--dubbo.protocol.port=22302","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture()
        try {
            val offline=Solon.context().getBean(OfflineResumeService::class.java)
            val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val actor=RecruitmentDb.Actor(JobRules.positiveId(root["id"]),root["name"].toString(),"employee")
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val category=RecruitmentDb.query("select c.id from hr_job_category c join hr_job_category p on p.id=c.parent_id where c.tenant_id=? and c.application_id=? and c.status='enabled' and p.status='enabled' order by c.id limit 1",RecruitmentDb.scope).single()
            val job=jobs.save(mapOf("jobCode" to "TYPE_${UUID.randomUUID().toString().take(8)}","title" to "文件筛选合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "文件类型筛选测试","requirements" to "仅合成资料","categoryId" to category["id"],"firstInterviewMode" to "human"),JobAccess.Actor(actor.id,actor.name))
            val jobId=JobRules.positiveId(job["id"])
            fun intake(filename:String,archived:Boolean=false,state:String="awaiting_review",legacy:Boolean=false)=RecruitmentDb.tx{db->
                val cid=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "文件筛选测试（非真人）","profile" to "{}","status" to "offline","revision" to 1),actor)
                val asset=if(legacy)null else RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to filename,"storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/octet-stream","byteSize" to 1,"sha256" to "a".repeat(64),"status" to "validated","uploadContext" to RecruitmentDb.encode(mapOf("intakeName" to "自定义收录名称.pdf","imageGroup" to filename.endsWith("PNG")))),actor)
                RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to cid,"jobId" to jobId,"assetId" to asset,"source" to "类型筛选测试","importKey" to UUID.randomUUID().toString(),"fileName" to if(legacy)filename else "旧文件名.pdf","state" to state,"archived" to archived,"revision" to 1),actor)
            }
            intake("original.PDF");intake("original.DOC");intake("original.docx");intake("group.PNG");intake("single.JpEg");intake("legacy.jpg",legacy=true)
            intake("archived.pdf",archived=true);intake("incomplete.doc",state="awaiting_file")
            fun list(type:String,extra:Map<String,Any?> = emptyMap())=offline.list(mapOf("fileType" to type)+extra,actor)
            fun rows(result:Map<String,Any?>)=(result["data"] as List<*>).map{RecruitmentDb.jsonMap(it)}
            assertEquals(6,rows(list("")).size)
            assertEquals(1,rows(list("pdf")).size)
            assertEquals(2,rows(list("word")).size,"Both DOC and DOCX match ignoring case")
            assertEquals(3,rows(list("image")).size,"Image groups and legacy JPG files are included")
            val paged=list("word",mapOf("pageSize" to 1,"page" to 2))
            assertEquals(1,rows(paged).size);assertEquals("2",RecruitmentDb.jsonMap(paged["pageInfo"])["count"].toString())
            assertEquals(2,rows(list("word",mapOf("keyword" to "自定义收录名称","processingState" to "uploaded"))).size)
            assertTrue(rows(list("word",mapOf("keyword" to "legacy"))).isEmpty())
            assertEquals(400,assertFailsWith<ZZException>{list("unsupported")}.code)
        }finally{try{fixture.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}
    }
}
