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
class ApplicationSortDatabaseTest {
    @Test fun `application query sorts numeric scores before paging and resets per request`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38113","--dubbo.protocol.port=22313","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try {
            val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            PlatformHolder.setTenant("zz");PlatformHolder.setApplication("hr")
            SessionContextHolder.withSession(Session("synthetic-sort",Date(),User(code="root",name=root["name"].toString()).apply{id=JobRules.positiveId(root["id"])},listOf("root"))) {
                RecruitmentDb.tx { db ->
                    RecruitmentDb.execute(db,"create temporary table hr_application (id bigint,tenant_id text,application_id text,job_id bigint,archived boolean,snapshot jsonb,found_time timestamp,update_time timestamp) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_ai_execution (id bigint,tenant_id text,application_id text,application_record_id bigint,kind text,state text,report jsonb,found_time timestamp) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_application_event (id bigint,tenant_id text,application_id text,application_record_id bigint,event_type text,payload jsonb,found_time timestamp) on commit drop",emptyList())
                    for(id in 1..9) {
                        val snapshot=mapOf("job" to mapOf("title" to if(id==1)"B"else"A"),"offlineReviewPending" to (id==9))
                        RecruitmentDb.execute(db,"insert into hr_application values (?,?,?,10,?,?::jsonb,?::timestamp,?::timestamp)",listOf(id,if(id==7)"foreign"else"zz","hr",id==8,RecruitmentDb.encode(snapshot),if(id==3)"2026-10-19 00:00:00"else"2026-10-20 00:00:00","2026-10-20 00:00:00"))
                        val score=when(id){1->100;2->9;3,4,5->80;else->100}
                        RecruitmentDb.execute(db,"insert into hr_ai_execution values (?, 'zz', 'hr', ?, 'screen', 'succeeded', ?::jsonb, '2026-10-20')",listOf(id,id,RecruitmentDb.encode(mapOf("score" to score))))
                    }
                    // Invalid historical scores are treated as absent instead of failing a numeric cast.
                    RecruitmentDb.execute(db,"update hr_ai_execution set report=?::jsonb where id=6",listOf(RecruitmentDb.encode(mapOf("score" to "invalid"))))
                    val config=ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
                    val scoreColumn=config["joins"]["cols"].single{it.asText().endsWith(" as screen_score")}.asText()
                    val listing=ApplicationList().apply {
                        applicationId="hr";modelId="recruitment";datasetId="applications"
                        initialize(DatasetConfig(table=TableConfig("hr_application","t1"),joins=JoinTableConfig(cols=listOf("t1.id","t1.job_id","t1.found_time","t1.snapshot->'job'->>'title' as title",scoreColumn)),conditions=ConditionConfig(items=listOf(ConditionItem(key="state",var_="t1.id",compare=40))),order=ApplicationSort.defaultOrder))
                    }
                    val sorts=listOf(mapOf("field" to "title","direction" to "asc"),mapOf("field" to "screenScore","direction" to "asc"),mapOf("field" to "foundTime","direction" to "desc"))
                    fun ids(page:Int, sort:Any?=sorts):List<Int> {
                        val result=listing.execute(Context(ZZUrl("hr","qw","applicationList","search"),mutableMapOf("recruitment.applications" to mapOf("page" to page,"pageSize" to 2,"sorts" to sort)))) as Map<*,*>
                        return (result["data"] as List<*>).map{RecruitmentDb.jsonMap(it)["id"].toString().toInt()}
                    }
                    assertEquals(listOf(2,5),ids(1))
                    assertEquals(listOf(4,3),ids(2))
                    assertEquals(listOf(6,1),ids(3))
                    assertEquals(ApplicationSort.defaultOrder,listing.getOrder())
                    assertEquals(listOf(6,5),ids(1,emptyList<Any>()))
                    assertEquals(listOf(2,5),ids(1))
                    RecruitmentDb.execute(db,"insert into hr_application_event values (100,'zz','hr',6,'screen_score_adjusted','{\"screenExecutionId\":\"6\",\"score\":0}'::jsonb,'2026-10-21')",emptyList())
                    assertEquals(listOf(6,2),ids(1),"Manual zero is sorted numerically before paging")
                }
            }
        } finally {
            PlatformHolder.clear()
            try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
