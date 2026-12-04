package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.settings.CategoryService
import com.zz.platform.sd.hr.settings.CompanyService
import org.anyline.util.ConfigTable
import org.noear.solon.Solon
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class SettingsDeleteDatabaseTest {
    @Test fun `settings deletion archives only unused unpublished records and preserves history and scope`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val companies=Solon.context().getBean(CompanyService::class.java)
        val categories=Solon.context().getBean(CategoryService::class.java)
        val actor=RecruitmentDb.Actor(0,"临时归档验证（非真实资料）","system")
        try {
            RecruitmentDb.tx { db ->
                // All writes target connection-local temporary tables, not existing business records.
                for(table in listOf("hr_company_profile","hr_job_category","hr_audit"))RecruitmentDb.execute(db,"create temporary table $table (like hr.$table including defaults) on commit drop",emptyList())
                RecruitmentDb.execute(db,"create temporary table hr_job (id bigint,tenant_id text,application_id text,category_id bigint,archived boolean) on commit drop",emptyList())
                RecruitmentDb.execute(db,"create temporary table hr_interviewer_category (id bigint,tenant_id text,application_id text,category_id bigint,enabled boolean) on commit drop",emptyList())
                fun company(name:String,status:String,version:Int=0)=RecruitmentDb.insert(db,"hr_company_profile",mapOf("name" to name,"summary" to "临时简介","content" to "原始临时内容","contact" to "","status" to status,"revision" to 1,"versionNo" to version),actor)
                fun category(code:String,parentId:Long?=null,status:String="enabled")=RecruitmentDb.insert(db,"hr_job_category",mapOf("code" to code,"name" to "临时分类 $code","parentId" to parentId,"status" to status,"sortOrder" to 0,"revision" to 1),actor)
                fun input(id:Long,revision:Int=1)=mapOf("id" to id.toString(),"expectedRevision" to revision)
                fun reject(code:Int,block:()->Unit){assertEquals(code,assertFailsWith<ZZException>(block=block).code)}

                val current=company("当前发布临时介绍","published",7)
                reject(409){companies.deleteInTransaction(input(current),actor,db)}
                val draft=company("临时草稿","draft")
                reject(409){companies.deleteInTransaction(input(draft,2),actor,db)}
                reject(400){companies.deleteInTransaction(input(draft)+mapOf("status" to "published"),actor,db)}
                assertEquals(true,companies.deleteInTransaction(input(draft),actor,db)["deleted"])
                reject(404){companies.detail(draft)}
                reject(404){companies.deleteInTransaction(input(draft),actor,db)}
                assertFalse(companies.list().any{it["id"]==draft.toString()})
                val saved=RecruitmentDb.row(db,"hr_company_profile",draft,"archived,content,revision")
                assertEquals(true,saved["archived"]);assertEquals("原始临时内容",saved["content"]);assertEquals(2,saved["revision"])
                val history=company("已撤下临时介绍","withdrawn",4)
                companies.deleteInTransaction(input(history),actor,db)
                assertEquals("当前发布临时介绍",companies.current()?.get("name"))
                assertEquals(false,RecruitmentDb.row(db,"hr_company_profile",current,"archived")["archived"])
                val foreignCompany=company("另一租户临时介绍","draft")
                RecruitmentDb.execute(db,"update hr_company_profile set tenant_id=? where id=?",listOf("another",foreignCompany))
                reject(404){companies.deleteInTransaction(input(foreignCompany),actor,db)}

                val parent=category("temporary_parent")
                val child=category("temporary_child",parent,"disabled")
                reject(409){categories.deleteInTransaction(input(parent),actor,db)}
                categories.deleteInTransaction(input(child),actor,db)
                categories.deleteInTransaction(input(parent),actor,db)
                val jobCategory=category("temporary_job")
                RecruitmentDb.execute(db,"insert into hr_job (id,tenant_id,application_id,category_id,archived) values (?,?,?,?,false)",listOf(1L)+RecruitmentDb.scope+jobCategory)
                reject(409){categories.deleteInTransaction(input(jobCategory),actor,db)}
                RecruitmentDb.execute(db,"update hr_job set archived=true where id=?",listOf(1L))
                categories.deleteInTransaction(input(jobCategory),actor,db)
                assertEquals(jobCategory.toString(),RecruitmentDb.query(db,"select category_id from hr_job where id=?",listOf(1L)).single()["categoryId"],"Historical reference remains intact")
                val interviewerCategory=category("temporary_interviewer")
                RecruitmentDb.execute(db,"insert into hr_interviewer_category (id,tenant_id,application_id,category_id,enabled) values (?,?,?,?,true)",listOf(2L)+RecruitmentDb.scope+interviewerCategory)
                // Legacy interviewer categories no longer block catalog maintenance.
                categories.deleteInTransaction(input(interviewerCategory),actor,db)
                val unused=category("temporary_unused")
                reject(409){categories.deleteInTransaction(input(unused,2),actor,db)}
                assertTrue(categories.options().any{it["value"]==unused.toString()})
                categories.deleteInTransaction(input(unused),actor,db)
                assertFalse(categories.options().any{it["value"]==unused.toString()})
                reject(404){categories.detail(unused)}
                reject(404){categories.jobCategory(db,unused)}
                val archived=RecruitmentDb.row(db,"hr_job_category",unused,"archived,status,revision,name")
                assertEquals(true,archived["archived"]);assertEquals("disabled",archived["status"]);assertEquals(2,archived["revision"]);assertEquals("临时分类 temporary_unused",archived["name"])
                val foreignCategory=category("temporary_foreign")
                RecruitmentDb.execute(db,"update hr_job_category set tenant_id=? where id=?",listOf("another",foreignCategory))
                reject(404){categories.deleteInTransaction(input(foreignCategory),actor,db)}
                val audit=RecruitmentDb.query(db,"select entity_type,entity_id,operation from hr_audit")
                assertEquals(2,audit.count{it["operation"]=="archive_company_profile"})
                assertEquals(5,audit.count{it["operation"]=="archive_category"})
            }
        } finally {
            try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
