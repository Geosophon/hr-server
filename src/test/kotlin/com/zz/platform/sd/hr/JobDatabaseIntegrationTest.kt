package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.db.getDb
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.db.transaction
import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.core.model.ZZUrl
import com.zz.platform.sd.core.model.User
import com.zz.platform.sd.core.model.Session
import com.zz.platform.sd.core.tool.SessionContextHolder
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRepository
import com.zz.platform.sd.core.exception.ZZException
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import org.noear.solon.cloud.CloudClient
import java.time.LocalDateTime
import java.util.Date
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.*

/** Explicit opt-in against the user-authorized local HR development database.
 * Creates synthetic jobs, retains versions and closes every job in finally.
 * Exercises repository/Anyline, while browser and HTTP checks exercise authorization.
 */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class JobDatabaseIntegrationTest {
    @Test fun `real Anyline version isolation concurrency and two table rollback`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        val repository=Solon.context().getBean(JobRepository::class.java)
        val root=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
        val actor=JobAccess.Actor(root.getLong("id"),root["name"].toString())
        val db=getDb(tenantId=JobAccess.TENANT,applicationId="hr")
        val identity=db.selects("select current_user as u,current_schema() as s").getRow(0)
        assertEquals("hr",identity["u"]);assertEquals("hr",identity["s"])
        val department=repository.departments().first()
        val category=db.selects("select c.id from hr_job_category c left join hr_job_category p on p.id=c.parent_id and p.tenant_id=c.tenant_id and p.application_id=c.application_id where c.tenant_id=? and c.application_id=? and c.status='enabled' and (c.parent_id is null or p.status='enabled') and not exists (select 1 from hr_job_category child where child.tenant_id=c.tenant_id and child.application_id=c.application_id and child.parent_id=c.id and child.status='enabled') order by c.id limit 1",configs{params(JobAccess.TENANT,"hr")}).getRow(0)
        // Synthetic in-process sessions test the business gate, not the platform login matrix.
        PlatformHolder.setTenant(JobAccess.TENANT);PlatformHolder.setApplication("hr")
        for(role in listOf("admin","super","hr_staff")) {
            SessionContextHolder.withSession(Session("synthetic-gate-test",Date(),User(code="test-user"),listOf(role))) {
                assertFails { JobAccess.admin(Context(ZZUrl("hr","qw","jobList","search"))) }
            }
        }
        PlatformHolder.clear()
        val code="HR_IT_"+System.currentTimeMillis()
        val draft=mapOf<String,Any?>("jobCode" to code,"title" to "自动化测试（非真实招聘）", "departmentId" to department["id"],
            "location" to "非真实测试地点","headcount" to 1,"targetType" to "campus","education" to "bachelor",
            "responsibilities" to "版本一职责","requirements" to "测试要求","internalNote" to "PRIVATE_IT","sortOrder" to 0)
        var id: Long?=null;var archived=false
        try {
            val first=repository.save(draft,actor);id=first["id"].toString().toLong()
            assertEquals("draft",first["status"])
            assertFails { repository.publicDetail(mapOf("id" to id)) }
            assertFails { repository.save(draft,actor) }
            assertFails { repository.save(draft+("status" to "published"),actor) }
            assertEquals(400,assertFailsWith<ZZException>{repository.publish(id,1,actor)}.code)
            assertTrue(repository.history(id).isEmpty())
            assertEquals("draft",repository.detail(id)["status"])
            val categorized=draft+("categoryId" to category["id"])
            repository.save(categorized+mapOf("id" to id,"expectedRevision" to 1),actor)
            val published=repository.publish(id,2,actor)
            assertEquals(3,published["revision"])
            assertEquals("版本一职责",repository.publicDetail(mapOf("id" to id))["responsibilities"])
            assertFalse(repository.publicDetail(mapOf("id" to id)).containsKey("internalNote"))
            assertFails { repository.publish(id,3,actor) }
            assertFails { repository.save(categorized+mapOf("id" to id,"expectedRevision" to 3,"responsibilities" to "版本二职责"),actor) }
            assertFails { repository.delete(id,3,actor) }
            repository.close(id,3,actor)
            assertFails { repository.publicDetail(mapOf("id" to id)) }
            val edited=repository.save(categorized+mapOf("id" to id,"expectedRevision" to 4,"responsibilities" to "版本二职责"),actor)
            assertEquals(5,edited["revision"])
            assertEquals("版本一职责",(repository.history(id).single()["snapshot"] as Map<*,*>)["responsibilities"])
            assertFails { repository.save(draft+mapOf("id" to id,"expectedRevision" to 2),actor) }
            val pool=Executors.newFixedThreadPool(2)
            val concurrentId=id
            try {
                val results=pool.invokeAll(List(2){Callable{runCatching{repository.publish(concurrentId,5,actor)}}}).map{it.get()}
                assertEquals(1,results.count{it.isSuccess});assertEquals(1,results.count{it.isFailure})
            } finally { pool.shutdownNow() }
            assertEquals(2,repository.history(id).size)
            assertEquals("版本二职责",repository.publicDetail(mapOf("id" to id))["responsibilities"])
            // Make the second table write fail after the first table changed, using the SAME Anyline transaction.
            assertFails {
                db.transaction {
                    db.execute(1,"update hr_job set internal_note=? where id=?",listOf(listOf("MUST_ROLL_BACK",id)))
                    val now=LocalDateTime.now()
                    db.execute(1,"insert into hr_job_version (id,tenant_id,application_id,job_id,version_no,source_revision,sort_order,snapshot,published_at,founder,founder_name,found_time,updater,updater_name,update_time) values (?,?,?,?,?,?,?,cast(? as jsonb),?,?,?,?,?,?,?)",
                        listOf(listOf(CloudClient.id().generate(),JobAccess.TENANT,"hr",-1L,1,1,0,"{}",now,actor.id,actor.name,now,actor.id,actor.name,now)))
                }
            }
            assertEquals("PRIVATE_IT",repository.detail(id)["internalNote"])
            assertEquals(2,repository.history(id).size)
            repository.close(id,6,actor)
            assertFails { repository.publicDetail(mapOf("id" to id)) }
            assertEquals(2,repository.history(id).size)
            assertFails { repository.close(id,7,actor) }
            repository.publish(id,7,actor) // Closed jobs may be reopened with a new immutable version.
            assertEquals(3,repository.history(id).size)
            assertFails { repository.delete(id,8,actor) }
            repository.close(id,8,actor)
            assertEquals(true,repository.delete(id,9,actor)["deleted"]);archived=true
            assertFails { repository.detail(id) };assertFails { repository.publicDetail(mapOf("id" to id)) }
            val retained=db.selects("select count(*) as n from hr_job_version where tenant_id=? and application_id=? and job_id=?",configs{params(JobAccess.TENANT,"hr",id)}).getRow(0)
            assertEquals(3,retained.getInt("n"))
        } finally {
            if(!archived)id?.let { val current=repository.detail(it);if(current["status"]=="published")repository.close(it,current["revision"].toString().toInt(),actor) }
            // stop() asynchronously exits the fork; stopBlock() closes resources without exiting JUnit.
            Solon.stopBlock()
        }
    }
}
