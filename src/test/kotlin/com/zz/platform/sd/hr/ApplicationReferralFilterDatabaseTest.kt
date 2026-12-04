package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.dataset.*
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.model.*
import com.zz.platform.sd.core.tool.SessionContextHolder
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration", matches="true")
class ApplicationReferralFilterDatabaseTest {
    @Test fun `referral filters compose before pagination and retain tenant visibility`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38129","--dubbo.protocol.port=22329","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try {
            val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            PlatformHolder.setTenant("zz");PlatformHolder.setApplication("hr")
            SessionContextHolder.withSession(Session("synthetic-referral-filter",Date(),User(code="root",name=root["name"].toString()).apply{id=JobRules.positiveId(root["id"])},listOf("root"))) {
                RecruitmentDb.tx { db ->
                    RecruitmentDb.execute(db,"create temporary table hr_application (id bigint,tenant_id text,application_id text,job_id bigint,archived boolean,snapshot jsonb,state text,current_round_no int,found_time timestamp,update_time timestamp) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_ai_execution (id bigint,tenant_id text,application_id text,application_record_id bigint,kind text,state text,report jsonb,found_time timestamp) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_application_event (id bigint,tenant_id text,application_id text,application_record_id bigint,event_type text,payload jsonb,found_time timestamp) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_interview_result (conclusion text) on commit drop",emptyList())
                    for(i in 1..9){
                        val snapshot=mapOf("job" to mapOf("title" to "synthetic"),"sourceType" to "offline")+when(i){
                            6->emptyMap()
                            5->mapOf("isReferral" to false,"referrerName" to "合成张三")
                            4->mapOf("isReferral" to true,"referrerName" to "合成李四")
                            else->mapOf("isReferral" to true,"referrerName" to "合成张三")
                        }
                        RecruitmentDb.execute(db,"insert into hr_application values (?,?,?,10,?,?::jsonb,'screening_manual',1,'2026-11-02','2026-11-02')",listOf(i,if(i==7)"foreign"else"zz",if(i==9)"foreign"else"hr",i==8,RecruitmentDb.encode(snapshot)))
                    }
                    RecruitmentDb.execute(db,"insert into hr_application values (10,'zz','hr',10,false,'{}'::jsonb,'closed',1,'2026-11-02','2026-11-02')",emptyList())
                    RecruitmentDb.execute(db,"insert into hr_application values (11,'foreign','hr',10,false,'{}'::jsonb,'closed',1,'2026-11-02','2026-11-02'),(12,'zz','foreign',10,false,'{}'::jsonb,'closed',1,'2026-11-02','2026-11-02'),(13,'zz','hr',10,true,'{}'::jsonb,'closed',1,'2026-11-02','2026-11-02'),(14,'zz','hr',10,false,'{\"offlineReviewPending\":true}'::jsonb,'closed',1,'2026-11-02','2026-11-02')",emptyList())
                    val config=ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
                    val conditions=config["conditions"]["items"].map{ConditionItem(key=it["key"].asText(),var_=it["var"].asText(),compare=it["compare"].asInt())}
                    val listing=ApplicationList().apply{
                        applicationId="hr";modelId="recruitment";datasetId="applications"
                        initialize(DatasetConfig(table=TableConfig("hr_application","t1"),joins=JoinTableConfig(cols=listOf("t1.id"),joins=listOf(
                            JoinConfig(type="LEFT",table="hr_interview_result",alias="ir",conditions="false")
                        )),conditions=ConditionConfig(items=conditions),order=ApplicationSort.defaultOrder))
                    }
                    var count=0L
                    fun rows(extra:Map<String,Any?> = emptyMap()):List<Int>{
                        val result=listing.execute(Context(ZZUrl("hr","qw","applicationList","search"),mutableMapOf("recruitment.applications" to (mapOf("page" to 1,"pageSize" to 100)+extra)))) as Map<*,*>
                        count=((result["pagination"] as Map<*,*>)["count"] as Number).toLong()
                        return (result["data"] as List<*>).map{RecruitmentDb.jsonMap(it)["id"].toString().toInt()}
                    }
                    assertEquals(listOf(6,5,4,3,2,1),rows())
                    assertEquals(6L,count)
                    assertEquals(emptyList(),rows(mapOf("state" to listOf("closed"))))
                    assertEquals(0L,count)
                    assertEquals(listOf(6,5),rows(mapOf("pageSize" to 2)))
                    assertEquals(6L,count)
                    assertEquals(listOf(4,3),rows(mapOf("pageSize" to 2,"page" to 2)))
                    assertEquals(listOf(4,3,2,1),rows(mapOf("isReferral" to "true")))
                    assertEquals(listOf(6,5),rows(mapOf("isReferral" to "false")),"Legacy unspecified applications are included as non-referral")
                    assertEquals(listOf(6,5),rows(mapOf("isReferral" to false)),"Boolean false is not treated as an empty filter")
                    assertEquals(listOf(3,2,1),rows(mapOf("referrerName" to " 张三 ")))
                    assertEquals(listOf(3,2,1),rows(mapOf("isReferral" to "true","referrerName" to "张三","sourceType" to "offline","state" to listOf("screening_manual"))))
                    assertEquals(emptyList(),rows(mapOf("isReferral" to "false","referrerName" to "张三")))
                    assertEquals(listOf(3,2),rows(mapOf("referrerName" to "张三","pageSize" to 2)))
                    assertEquals(3L,count)
                    assertEquals(listOf(1),rows(mapOf("referrerName" to "张三","pageSize" to 2,"page" to 2)))
                    assertEquals(emptyList(),rows(mapOf("referrerName" to "张三' or true --")))
                    assertEquals(listOf(6,5,4,3,2,1),rows(mapOf("isReferral" to "","referrerName" to "")))
                    assertEquals(listOf(10,6,5,4,3,2,1),rows(mapOf("showAll" to 1)))
                    assertEquals(7L,count)
                    assertEquals(listOf(10,6),rows(mapOf("showAll" to true,"pageSize" to 2)))
                    assertEquals(7L,count)
                    assertEquals(listOf(5,4),rows(mapOf("showAll" to 1,"pageSize" to 2,"page" to 2)))
                    assertEquals(listOf(10),rows(mapOf("showAll" to true,"state" to listOf("closed"))))
                    assertEquals(1L,count)
                    assertEquals(listOf(4,3,2,1),rows(mapOf("showAll" to 1,"isReferral" to "true")))
                    assertEquals(emptyList(),rows(mapOf("showAll" to 0,"state" to listOf("closed"))))
                    assertEquals(listOf(6,5,4,3,2,1),rows(mapOf("showAll" to false)))
                    assertEquals(listOf(6,5,4,3,2,1),rows())
                    assertEquals(400,assertFailsWith<com.zz.platform.sd.core.exception.ZZException> { rows(mapOf("showAll" to "true")) }.code)
                }
            }
        }finally{
            PlatformHolder.clear()
            try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
