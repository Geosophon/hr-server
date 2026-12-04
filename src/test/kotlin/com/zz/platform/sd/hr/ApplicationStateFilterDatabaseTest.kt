package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.dataset.ConditionItem
import com.zz.platform.sd.core.dataset.ConditionConfig
import com.zz.platform.sd.hr.recruitment.ApplicationStateFilter
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ApplicationStateFilterDatabaseTest {
    @Test fun `latest screening stage unions filters without leaking tenant archived or job scope`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38112","--dubbo.protocol.port=22312","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try {
            RecruitmentDb.tx { db ->
                RecruitmentDb.execute(db,"create temporary table hr_application (id bigint,tenant_id text,application_id text,state text,job_id bigint,archived boolean) on commit drop",emptyList())
                RecruitmentDb.execute(db,"create temporary table hr_ai_execution (id bigint,tenant_id text,application_id text,application_record_id bigint,kind text,state text,found_time timestamp) on commit drop",emptyList())
                for(id in 1..15)RecruitmentDb.execute(db,"insert into hr_application values (?,?,?,?,?,?)",listOf(id,if(id==13)"foreign"else"zz",if(id==14)"foreign"else"hr",when(id){10->"screening_pending";11->"hired";else->"screening_manual"},if(id==15)20 else 10,id==12))
                var execution=0
                fun task(app:Int,state:String,kind:String="screen",tenant:String="zz",application:String="hr",time:String="2026-10-19 00:00:00") {
                    RecruitmentDb.execute(db,"insert into hr_ai_execution values (?,?,?,?,?,?,?::timestamp)",listOf(++execution,tenant,application,app,kind,state,time))
                }
                for((index,state) in listOf("pending","running","retry_wait","succeeded","needs_review","failed","unknown","cancelled").withIndex())task(index+1,state)
                task(4,"running","recommend",time="2026-10-20 00:00:00")
                task(4,"running",tenant="foreign",time="2026-10-20 00:00:00")
                task(4,"running",application="foreign",time="2026-10-20 00:00:00")
                task(5,"running",time="2026-10-18 00:00:00")
                task(6,"pending");task(6,"blocked") // Same timestamp: highest ID wins.
                task(11,"running") // A stale active task cannot override the hiring stage.
                RecruitmentDb.execute(db,"alter table hr_application add column latest_interview_result_id bigint",emptyList())
                RecruitmentDb.execute(db,"create temporary table hr_interview_result (id bigint,tenant_id text,application_id text,conclusion text) on commit drop",emptyList())
                for(id in 16..20) {
                    RecruitmentDb.execute(db,"insert into hr_application values (?,'zz','hr',?,10,false,?)",listOf(id,if(id==19)"interview_passed"else"decision_pending",id))
                    RecruitmentDb.execute(db,"insert into hr_interview_result values (?,?, 'hr',?)",listOf(id,if(id==20)"foreign"else"zz",when(id){17->"hire";18->null;else->"reserve"}))
                }
                val mapper=ObjectMapper().setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                val config=mapper.readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
                val stateConfig=config["conditions"]["items"].single{it["key"].asText()=="state"}
                val state=ConditionItem(key="state",var_=stateConfig["var"].asText(),compare=stateConfig["compare"].asInt())
                val scope=listOf(
                    ConditionItem(var_="t1.tenant_id",values=listOf("zz")),
                    ConditionItem(var_="t1.application_id",values=listOf("hr")),
                    ConditionItem(var_="t1.archived",values=listOf(false)),
                    ConditionItem(var_="t1.job_id",values=listOf(10))
                )
                fun ids(value:Any?):List<Int> {
                    val condition=ApplicationStateFilter.condition(state,ApplicationStateFilter.normalize(value))
                    val query=ApplicationStateFilter.queryConfig(ConditionConfig(items=listOf(condition)+scope))
                    return db.selects("select t1.id from hr_application t1 left join hr_interview_result ir on ir.id=t1.latest_interview_result_id and ir.tenant_id=t1.tenant_id and ir.application_id=t1.application_id",query).map{it.getInt("id")}.sorted()
                }
                assertEquals(listOf(1,2,3),ids(listOf("screening_running")))
                assertEquals((4..9).toList(),ids("screening_review"))
                assertEquals((1..9).toList(),ids("screening_manual"))
                assertEquals(listOf(1,2,3,11),ids(listOf("screening_running","hired")))
                assertEquals((1..11).toList()+(16..20).toList(),ids(emptyList<String>()))
                assertEquals(listOf(10),ids("screening_pending"))
                assertEquals(listOf(16),ids("reserve"))
                assertEquals(listOf(17,18,20),ids("decision_pending"))
                assertEquals(listOf(16,17,18,20),ids(listOf("reserve","decision_pending")))
                assertEquals(listOf(1,2,3,16),ids(listOf("reserve","screening_running")))
                assertEquals(listOf(19),ids("interview_passed"))
                assertEquals(emptyList(),ids("hired') or 1=1 --"))
                RecruitmentDb.execute(db,"alter table hr_application add column current_round_no integer",emptyList())
                val stages=listOf("waiting_interview","interview_confirming","interview_scheduled","interview_active","interview_evaluation","interview_passed")
                for((index,stage) in stages.withIndex())for(round in listOf(1,2,3,12)) {
                    RecruitmentDb.execute(db,"insert into hr_application values (?,'zz','hr',?,10,false,null,?)",listOf(100+index*20+round,stage,round))
                }
                RecruitmentDb.execute(db,"insert into hr_application values (300,'zz','hr','first_scheduled',10,false,null,null),(301,'zz','hr','second_scheduled',10,false,null,null),(302,'zz','hr','interview_scheduled',10,false,null,null),(303,'foreign','hr','interview_scheduled',10,false,null,1),(304,'zz','hr','interview_scheduled',10,true,null,1),(305,'zz','hr','interview_scheduled',20,false,null,1)",emptyList())
                RecruitmentDb.execute(db,"insert into hr_application values (306,'zz','hr','first_active',10,false,null,null),(307,'foreign','hr','interview_scheduled',10,false,null,99),(308,'zz','foreign','interview_scheduled',10,false,null,98),(309,'zz','hr','interview_scheduled',10,true,null,97),(310,'zz','hr','interview_scheduled',20,false,null,96)",emptyList())
                RecruitmentDb.execute(db,"insert into hr_application values (311,'zz','hr','first_manual_pending',10,false,null,null),(312,'zz','hr','waiting_first',10,false,null,null),(313,'zz','hr','first_evaluation',10,false,null,null),(314,'zz','hr','first_review',10,false,null,null),(315,'zz','hr','waiting_second',10,false,null,null),(316,'zz','hr','second_evaluation',10,false,null,null),(317,'foreign','hr','waiting_first',10,false,null,null),(318,'zz','foreign','first_evaluation',10,false,null,null),(319,'zz','hr','waiting_second',10,true,null,null),(320,'zz','hr','second_evaluation',20,false,null,null)",emptyList())
                for((index,stage) in stages.withIndex())for(round in listOf(1,2,3,12)) {
                    val aliases=when {
                        stage=="waiting_interview"&&round==1->listOf(311,312)
                        stage=="waiting_interview"&&round==2->listOf(315)
                        stage=="interview_evaluation"&&round==1->listOf(313,314)
                        stage=="interview_evaluation"&&round==2->listOf(316)
                        stage=="interview_scheduled"&&round==1->listOf(300,302)
                        stage=="interview_scheduled"&&round==2->listOf(301)
                        stage=="interview_active"&&round==1->listOf(306)
                        else->emptyList()
                    }
                    val previous=if(stage=="interview_passed"&&round==1)listOf(19)else emptyList()
                    assertEquals(previous+listOf(100+index*20+round)+aliases,ids("$stage:$round"))
                }
                assertEquals(listOf(1,2,3,16,101,142,301,311,312),ids(listOf("screening_running","reserve","waiting_interview:1","interview_scheduled:2")))
                assertEquals(listOf(181,182,313,314,316),ids(listOf("interview_evaluation:1","interview_evaluation:2")))
                assertEquals(listOf(314),ids("first_review"))
                assertEquals(listOf(181,313,314),ids(listOf("first_review","interview_evaluation:1")))
                assertEquals(listOf(141,142,143,152,302),ids("interview_scheduled"))
                assertEquals(listOf(300),ids("first_scheduled"))
                val roundScope=ConditionConfig(items=listOf(
                    ConditionItem(var_="t1.tenant_id",values=listOf("zz")),
                    ConditionItem(var_="t1.application_id",values=listOf("hr")),
                    ConditionItem(var_="t1.archived",values=listOf(false)),
                    ConditionItem(var_="t1.job_id",values=listOf(10))
                ))
                assertEquals(listOf(12),ApplicationStateFilter.roundOptions(roundScope))
            }
        } finally {
            try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
