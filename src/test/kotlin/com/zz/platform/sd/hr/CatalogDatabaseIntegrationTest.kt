package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRepository
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.settings.CategoryService
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import kotlin.test.*

/** Only synthetic category/job records; retains history and stops the synthetic job. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class CatalogDatabaseIntegrationTest {
    @Test fun `scoped hierarchy inactive references and immutable publishing work with Anyline`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        val categories=Solon.context().getBean(CategoryService::class.java)
        val jobs=Solon.context().getBean(JobRepository::class.java)
        val user=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
        val actor=RecruitmentDb.Actor(user.getLong("id"),user["name"].toString(),"employee")
        val jobActor=JobAccess.Actor(actor.id,actor.name)
        val stamp=System.currentTimeMillis();val prefix="test_cat_$stamp"
        var parent:Map<String,Any?>?=null;var child:Map<String,Any?>?=null;var jobId:Long?=null
        try {
            val parentRow=categories.save(mapOf("code" to "${prefix}_root","name" to "合成分类_$stamp","status" to "enabled"),actor);parent=parentRow
            val parentId=parentRow["id"].toString().toLong()
            val childRow=categories.save(mapOf("code" to "${prefix}_leaf","name" to "合成叶子","parentId" to parentId.toString()),actor);child=childRow
            val childId=childRow["id"].toString().toLong()
            val parentInput=parentRow.filterKeys{it in setOf("id","code","name","parentId","status","sortOrder")}
            assertFailsWith<ZZException>{categories.save(mapOf("code" to "${prefix}_third","name" to "无效三级","parentId" to childId),actor)}
            assertFailsWith<ZZException>{categories.save(parentInput+mapOf("expectedRevision" to 1,"parentId" to childId),actor)}
            assertEquals(409,assertFailsWith<ZZException>{categories.save(parentInput+mapOf("expectedRevision" to 1,"status" to "disabled"),actor)}.code)
            assertFailsWith<ZZException>{categories.save(mapOf("code" to "${prefix}_leaf","name" to "重复编号"),actor)}
            val department=jobs.departments().first()
            val draft=mapOf<String,Any?>("jobCode" to "CAT_JOB_$stamp","title" to "合成分类面试测试","departmentId" to department["id"],"location" to "上海","headcount" to 1,"targetType" to "campus","education" to "bachelor","responsibilities" to "合成测试职责","requirements" to "合成测试要求","categoryId" to childId.toString(),"interviewDurationMinutes" to 45,"firstInterviewMode" to "human")
            val saved=jobs.save(draft,jobActor);val id=saved["id"].toString().toLong();jobId=id
            jobs.publish(id,1,jobActor)
            val original=jobs.publicDetail(mapOf("id" to id))
            assertEquals(45,original["interviewDurationMinutes"]);assertEquals("human",original["firstInterviewMode"])
            assertTrue(original["categoryName"].toString().endsWith(" / 合成叶子"))
            val childInput=childRow.filterKeys{it in setOf("id","code","name","parentId","status","sortOrder")}
            child=categories.save(childInput+mapOf("expectedRevision" to 1,"name" to "合成叶子改名"),actor)
            assertEquals(original["categoryName"],jobs.publicDetail(mapOf("id" to id))["categoryName"])
            jobs.close(id,2,jobActor)
            jobs.save(draft+mapOf("id" to id,"expectedRevision" to 3,"interviewDurationMinutes" to 60),jobActor)
            assertEquals(45,(jobs.history(id).single()["snapshot"] as Map<*,*>)["interviewDurationMinutes"])
            jobs.publish(id,4,jobActor)
            val published=jobs.publicDetail(mapOf("id" to id))
            assertEquals(60,published["interviewDurationMinutes"])
            assertTrue(published["categoryName"].toString().endsWith(" / 合成叶子改名"))
            assertEquals(1,jobs.publicList(mapOf("keyword" to "合成分类面试测试","categoryId" to childId.toString()))["data"].let{(it as List<*>).size})
            child=categories.save(childInput+mapOf("expectedRevision" to 2,"name" to "合成叶子改名","status" to "disabled"),actor)
            assertFailsWith<ZZException>{jobs.save(draft+("jobCode" to "CAT_DISABLED_$stamp"),jobActor)}
            assertEquals(published,jobs.publicDetail(mapOf("id" to id)))
            assertEquals(2,jobs.history(id).size)
            jobs.close(id,5,jobActor)
            assertFailsWith<ZZException>{jobs.publish(id,6,jobActor)}
            assertEquals(2,jobs.history(id).size)
        } finally {
            try {
                jobId?.let{id->var current=jobs.detail(id);if(current["status"]=="published")current=jobs.close(id,current["revision"].toString().toInt(),jobActor);jobs.delete(id,current["revision"].toString().toInt(),jobActor)}
                child?.let{row->val current=categories.detail(row["id"].toString().toLong());if(current["status"]=="enabled")categories.save(current.filterKeys{it in setOf("id","code","name","parentId","status","sortOrder")}+mapOf("expectedRevision" to current["revision"],"status" to "disabled"),actor)}
                parent?.let{row->val current=categories.detail(row["id"].toString().toLong());categories.save(current.filterKeys{it in setOf("id","code","name","parentId","status","sortOrder")}+mapOf("expectedRevision" to current["revision"],"status" to "disabled"),actor)}
            } finally {Solon.stopBlock()}
        }
    }
}
