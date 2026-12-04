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
class ApplicationScoreFilterDatabaseTest {
    @Test fun `score range uses displayed latest score and filters before pagination`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38114","--dubbo.protocol.port=22314","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try {
            val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            PlatformHolder.setTenant("zz");PlatformHolder.setApplication("hr")
            SessionContextHolder.withSession(Session("synthetic-score-filter",Date(),User(code="root",name=root["name"].toString()).apply{id=JobRules.positiveId(root["id"])},listOf("root"))) {
                RecruitmentDb.tx { db ->
                    RecruitmentDb.execute(db,"create temporary table hr_application (id bigint,tenant_id text,application_id text,job_id bigint,archived boolean,snapshot jsonb,state text,found_time timestamp,update_time timestamp) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_interview_result (conclusion text) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_candidate (name text) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_resume_version (education_level text,school text,major text,intended_location text) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_ai_execution (id bigint,tenant_id text,application_id text,application_record_id bigint,kind text,state text,report jsonb,found_time timestamp) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_application_event (id bigint,tenant_id text,application_id text,application_record_id bigint,event_type text,payload jsonb,found_time timestamp) on commit drop",emptyList())
                    val scores=listOf<Any?>(0,79.9,80,80.5,90,100,"invalid",null,90,90,50,85,85,85,85,101,30,60,60,90,85)
                    for ((index,score) in scores.withIndex()) {
                        val id=index+1
                        val snapshot=mapOf("job" to mapOf("title" to "synthetic"),"sourceType" to "offline","offlineReviewPending" to (id==15))
                        RecruitmentDb.execute(db,"insert into hr_application values (?,?,?,10,?,?::jsonb,?,'2026-10-26','2026-10-26')",listOf(id,if(id==12)"foreign"else"zz",if(id==13)"foreign"else"hr",id==14,RecruitmentDb.encode(snapshot),if(id==3)"hired"else"screening_manual"))
                        if(score!=null)RecruitmentDb.execute(db,"insert into hr_ai_execution values (?,'zz','hr',?,'screen',?,?::jsonb,'2026-10-26')",listOf(id,id,when(id){9->"running";20->"needs_review";else->"succeeded"},RecruitmentDb.encode(mapOf("score" to score))))
                    }
                    RecruitmentDb.execute(db,"insert into hr_ai_execution values (100,'zz','hr',10,'screen','failed','{}','2026-10-27'),(101,'zz','hr',21,'recommend','running','{}','2026-10-27')",emptyList())
                    RecruitmentDb.execute(db,"alter table hr_application add column current_round_no int default 1",emptyList())
                    fun event(id:Int,app:Int,type:String,payload:Map<String,Any>,tenant:String="zz") {
                        RecruitmentDb.execute(db,"insert into hr_application_event values (?,?,'hr',?,?,?::jsonb,'2026-10-27')",listOf(id,tenant,app,type,RecruitmentDb.encode(payload)))
                    }
                    event(200,11,"screen_score_adjusted",mapOf("screenExecutionId" to "11","score" to 80))
                    event(201,17,"screen_score_adjusted",mapOf("screenExecutionId" to "17","score" to 85))
                    event(202,17,"screen_requested",emptyMap())
                    event(203,18,"screen_score_adjusted",mapOf("screenExecutionId" to "old","score" to 85))
                    event(204,19,"screen_score_adjusted",mapOf("screenExecutionId" to "19","score" to 85),"foreign")
                    val config=ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
                    val scoreColumn=config["joins"]["cols"].single{it.asText().endsWith(" as screen_score")}.asText()
                    val conditions=config["conditions"]["items"].map{ConditionItem(key=it["key"].asText(),var_=it["var"].asText(),compare=it["compare"].asInt())}
                    val listing=ApplicationList().apply {
                        applicationId="hr";modelId="recruitment";datasetId="applications"
                        initialize(DatasetConfig(table=TableConfig("hr_application","t1"),joins=JoinTableConfig(cols=listOf("t1.id",scoreColumn),joins=listOf(
                            JoinConfig(type="LEFT",table="hr_interview_result",alias="ir",conditions="false"),
                            JoinConfig(type="LEFT",table="hr_candidate",alias="c",conditions="false"),
                            JoinConfig(type="LEFT",table="hr_resume_version",alias="rv",conditions="false")
                        )),conditions=ConditionConfig(items=conditions),order=ApplicationSort.defaultOrder))
                    }
                    var count=0L
                    fun rows(min:Any?=null,max:Any?=null,extra:Map<String,Any?> = emptyMap()):List<Int> {
                        val result=listing.execute(Context(ZZUrl("hr","qw","applicationList","search"),mutableMapOf("recruitment.applications" to (mapOf("page" to 1,"pageSize" to 100,"scoreMin" to min,"scoreMax" to max)+extra)))) as Map<*,*>
                        count=((result["pagination"] as Map<*,*>)["count"] as Number).toLong()
                        return (result["data"] as List<*>).map{RecruitmentDb.jsonMap(it)["id"].toString().toInt()}
                    }
                    assertEquals(listOf(21,20,11,5,4,3),rows(80,90))
                    assertEquals(listOf(11,3),rows(80,80),"Both bounds are inclusive")
                    assertEquals(listOf(1),rows(0,0),"A zero score is included")
                    assertEquals(listOf(6),rows(100,null))
                    assertEquals(listOf(1),rows(null,0))
                    assertEquals(listOf(4),rows(80.5,80.5))
                    assertEquals(listOf(3),rows(80,90,mapOf("state" to listOf("hired"),"sourceType" to "offline","keyword" to "synthetic")))
                    assertEquals(listOf(21,20),rows(80,90,mapOf("pageSize" to 2)))
                    assertEquals(listOf(11,5),rows(80,90,mapOf("page" to 2,"pageSize" to 2)))
                    assertEquals(6L,count,"Pagination count includes only matching scores")
                    assertEquals(emptyList(),rows(91,99))
                    assertEquals(0L,count)
                    assertEquals(listOf(20,5,21,4,11,3),rows(80,90,mapOf("sorts" to listOf(mapOf("field" to "screenScore","direction" to "desc")))))
                    assertEquals(17,rows("",null).size,"Clearing bounds restores unscored visible records")
                }
            }
        } finally {
            PlatformHolder.clear()
            try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
