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
class ApplicationKeywordFilterDatabaseTest {
    @Test fun `six keyword fields compose with filters before pagination and preserve visibility`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38126","--dubbo.protocol.port=22326","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try {
            val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            PlatformHolder.setTenant("zz");PlatformHolder.setApplication("hr")
            SessionContextHolder.withSession(Session("synthetic-keyword",Date(),User(code="root",name=root["name"].toString()).apply{id=JobRules.positiveId(root["id"])},listOf("root"))) {
                RecruitmentDb.tx { db ->
                    RecruitmentDb.execute(db,"create temporary table hr_application (id bigint,tenant_id text,application_id text,job_id bigint,candidate_id bigint,resume_version_id bigint,archived boolean,snapshot jsonb,state text,current_round_no int,found_time timestamp,update_time timestamp) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_candidate (id bigint,name text) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_interview_result (conclusion text) on commit drop",emptyList())
                    RecruitmentDb.execute(db,"create temporary table hr_resume_version (id bigint,tenant_id text,application_id text,education_level text,school text,major text,intended_location text) on commit drop",emptyList())
                    val base=870000000000000L
                    for(i in 1..10) {
                        val snapshot=mapOf("job" to mapOf("title" to "合成算法岗"),"profile" to mapOf("name" to if(i==2)"快照姓名"else""),"sourceType" to "offline","offlineReviewPending" to (i==10))
                        RecruitmentDb.execute(db,"insert into hr_application values (?,?,?,10,?,?,?,?::jsonb,'screening_manual',1,'2026-10-29','2026-10-29')",listOf(base+i,if(i==7)"foreign"else"zz",if(i==8)"foreign"else"hr",base+i,if(i==6)null else base+i,i==9,RecruitmentDb.encode(snapshot)))
                        RecruitmentDb.execute(db,"insert into hr_candidate values (?,?)",listOf(base+i,if(i==6)"回退姓名"else"候选姓名$i"))
                        if(i!=6) RecruitmentDb.execute(db,"insert into hr_resume_version values (?,'zz','hr','硕士','合成大学','合成计算机','北京、上海')",listOf(base+i))
                    }
                    val config=ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
                    val fields=setOf("candidate_name","title","education","school","major","location")
                    val cols=config["joins"]["cols"].map{it.asText()}.filter{col->fields.any{col.endsWith(" as $it")}}
                    val conditions=config["conditions"]["items"].map{ConditionItem(key=it["key"].asText(),var_=it["var"].asText(),compare=it["compare"].asInt())}
                    val listing=ApplicationList().apply {
                        applicationId="hr";modelId="recruitment";datasetId="applications"
                        initialize(DatasetConfig(table=TableConfig("hr_application","t1"),joins=JoinTableConfig(cols=listOf("t1.id")+cols,joins=listOf(
                            JoinConfig(type="INNER",table="hr_candidate",alias="c",conditions="c.id=t1.candidate_id"),
                            JoinConfig(type="LEFT",table="hr_resume_version",alias="rv",conditions="rv.id=t1.resume_version_id and rv.tenant_id=t1.tenant_id and rv.application_id=t1.application_id"),
                            JoinConfig(type="LEFT",table="hr_interview_result",alias="ir",conditions="false")
                        )),conditions=ConditionConfig(items=conditions),order=ApplicationSort.defaultOrder))
                    }
                    var count=0L
                    fun rows(word:String?=null,extra:Map<String,Any?> = emptyMap()):List<Int> {
                        val result=listing.execute(Context(ZZUrl("hr","qw","applicationList","search"),mutableMapOf("recruitment.applications" to (mapOf("page" to 1,"pageSize" to 100,"keyword" to word)+extra)))) as Map<*,*>
                        count=((result["pagination"] as Map<*,*>)["count"] as Number).toLong()
                        return (result["data"] as List<*>).map{(RecruitmentDb.jsonMap(it)["id"].toString().toLong()-base).toInt()}
                    }
                    assertEquals(listOf(6,5,4,3,2,1),rows("算法"))
                    assertEquals(listOf(2),rows("快照姓名"))
                    assertEquals(listOf(6),rows("回退姓名"),"A missing resume does not prevent a name match")
                    assertEquals(emptyList(),rows("候选姓名2"),"Name matches the displayed snapshot before the fallback")
                    for(word in listOf("硕士","合成大学","计算机","上海")) assertEquals(listOf(5,4,3,2,1),rows(word),word)
                    assertEquals(listOf(5,4,3,2,1),rows("大学",mapOf("location" to "北京","state" to listOf("screening_manual"),"sourceType" to "offline")))
                    assertEquals(emptyList(),rows("大学",mapOf("location" to "深圳")))
                    assertEquals(listOf(5,4),rows("大学",mapOf("pageSize" to 2)))
                    assertEquals(listOf(3,2),rows("大学",mapOf("page" to 2,"pageSize" to 2)))
                    assertEquals(5L,count)
                    assertEquals(emptyList(),rows("合成' or 1=1 --"))
                    assertEquals(0L,count)
                    for(word in listOf(null,"")) assertEquals(listOf(6,5,4,3,2,1),rows(word))
                }
            }
        } finally {
            PlatformHolder.clear()
            try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
