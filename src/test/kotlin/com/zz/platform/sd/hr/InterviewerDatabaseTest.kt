package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.interviewer.InterviewerService
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class InterviewerDatabaseTest {
    @Test fun `platform employee preferences are scoped revisioned and own settings share quota`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test","--hr.interviewer.allow-root-fixture=true"))
        val service=Solon.context().getBean(InterviewerService::class.java)
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val user=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
        val actor=RecruitmentDb.Actor(user.getLong("id"),user["name"].toString(),"employee")
        var id:Long?=null
        try {
            val existing=RecruitmentDb.query("select i.id,i.revision from hr_interviewer i where i.tenant_id=? and i.application_id=? and i.employee_id=? and i.enabled=false and exists(select 1 from hr_audit a where a.tenant_id=i.tenant_id and a.application_id=i.application_id and a.entity_type='interviewer' and a.entity_id=i.id and a.operation='archive_synthetic_preferences' and a.found_time>=i.update_time)",RecruitmentDb.scope+actor.id).firstOrNull()
            val all=RecruitmentDb.query("select id from hr_interviewer where tenant_id=? and application_id=? and employee_id=?",RecruitmentDb.scope+actor.id)
            assertTrue(all.isEmpty()||existing!=null,"Do not overwrite real or subsequently edited root preferences")
            val before=existing?.let{RecruitmentDb.query("select count(*) as n from hr_interviewer_availability where tenant_id=? and application_id=? and interviewer_id=?",RecruitmentDb.scope+it["id"].toString().toLong()).single()["n"].toString().toInt()}?:0
            assertTrue(service.employees().any{it["value"].toString()==actor.id.toString()})
            val window=mapOf("weekday" to 1,"start" to "09:00","end" to "12:00")
            val input=mapOf("employeeId" to actor.id,"jobIds" to emptyList<Any>(),"windows" to listOf(window),"exceptions" to listOf(mapOf("date" to "2026-10-12","start" to "09:00","end" to "10:00","available" to false,"reason" to "合成时间例外")))
            val saved=service.save(input+(existing?.let{mapOf("id" to it["id"],"expectedRevision" to it["revision"])}?:emptyMap()),actor);val revision=saved["revision"].toString().toInt();val iid=saved["id"].toString().toLong();id=iid
            assertEquals(3,saved["weeklyLimit"]);assertEquals("Asia/Shanghai",saved["timezone"]);assertEquals(1,(saved["windows"] as List<*>).size)
            assertEquals(actor.id.toString(),saved["employeeId"].toString())
            assertEquals(409,assertFailsWith<ZZException>{service.save(input,actor)}.code)
            assertEquals(403,assertFailsWith<ZZException>{service.myDetail(RecruitmentDb.Actor(actor.id+1,"另一个合成身份","employee"))}.code)
            val own=service.saveMine(mapOf("expectedRevision" to revision,"windows" to listOf(window+mapOf("start" to "10:00")),"exceptions" to emptyList<Any>()),actor)
            assertEquals(revision+1,own["revision"]);assertEquals(3,own["weeklyLimit"])
            assertEquals(400,assertFailsWith<ZZException>{service.saveMine(mapOf("expectedRevision" to revision+1,"employeeId" to actor.id+1),actor)}.code)
            assertEquals(400,assertFailsWith<ZZException>{service.saveMine(mapOf("expectedRevision" to revision+1,"weeklyLimit" to 31),actor)}.code)
            assertEquals(409,assertFailsWith<ZZException>{service.saveMine(mapOf("expectedRevision" to revision,"windows" to emptyList<Any>()),actor)}.code)
            assertEquals(1,RecruitmentDb.query("select count(*) as n from hr_interviewer_availability where tenant_id=? and application_id=? and interviewer_id=? and enabled=true",RecruitmentDb.scope+iid).single()["n"].toString().toInt())
            assertEquals(before+2,RecruitmentDb.query("select count(*) as n from hr_interviewer_availability where tenant_id=? and application_id=? and interviewer_id=?",RecruitmentDb.scope+iid).single()["n"].toString().toInt())
        }finally{
            try{id?.let{RecruitmentDb.tx{db->val old=service.row(it,db,true);RecruitmentDb.update(db,"hr_interviewer",it,mapOf("enabled" to false,"employeeName" to "root合成偏好（已停用）","revision" to old["revision"].toString().toInt()+1),RecruitmentDb.system)
                RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "interviewer","entityId" to it,"operation" to "archive_synthetic_preferences","reason" to "仅root合成联调设置，结束后停用；未授权其他人员","metadata" to "{}"),RecruitmentDb.system)}}}
            finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
