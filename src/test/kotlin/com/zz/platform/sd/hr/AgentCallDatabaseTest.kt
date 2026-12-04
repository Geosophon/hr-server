package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.AgentCallService
import com.zz.platform.sd.hr.ai.AgentService
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Only new ledger rows are changed; no model requests or real applications are modified. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class AgentCallDatabaseTest {
    @Test fun `ledger retains draft published partial and failed calls and enforces scope`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38086","--dubbo.protocol.port=22227","--hr.worker.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val calls=Solon.context().getBean(AgentCallService::class.java);val agents=Solon.context().getBean(AgentService::class.java)
        val ids=mutableListOf<Long>();val parents=mutableListOf<Long>();var foreign:Long?=null
        try {
            val version=RecruitmentDb.query("select id,agent_id,kind from hr_agent_version where tenant_id=? and application_id=? and kind='screen' order by id desc limit 1",RecruitmentDb.scope).single()
            val agent=JobRules.positiveId(version["agentId"]);val vid=JobRules.positiveId(version["id"]);val kind=version["kind"].toString()
            val model=mapOf("name" to "合成日志验证","credentialRef" to "must-not-leak","apiKey" to "must-not-leak")
            fun start(source:String="agent_debug",published:Boolean=false)=calls.start(agent,if(published)vid else null,kind,source,agent,1,prompt="合成提示词",input=mapOf("text" to "合成输入"),model=model).also{ids+=it}
            val draft=start()
            assertFailsWith<java.io.IOException>{calls.stream(draft){emit->emit(mapOf("type" to "reasoning","text" to "合成模型说明"));emit(mapOf("type" to "content","text" to "已收到的部分回复"));throw java.io.IOException("synthetic interrupted")}}
            var row=(calls.list(agent)["datas"] as List<Map<String,Any?>>).single{it["id"].toString()==draft.toString()}
            assertEquals("running",row["state"]);assertEquals("已收到的部分回复",row["outputText"]);assertNull(row["agentVersionId"])
            val stream=row["streamEvents"] as List<Map<String,Any?>>
            assertEquals(listOf("start","reasoning","content","error"),stream.map{it["type"]})
            assertEquals("已收到的部分回复",stream[2]["text"])
            calls.failure(draft,ZZException(503,"合成连接失败"))
            row=(calls.list(agent)["datas"] as List<Map<String,Any?>>).single{it["id"].toString()==draft.toString()}
            assertEquals("blocked",row["state"]);assertEquals("合成连接失败",row["errorMessage"]);assertNotNull(row["finishedAt"])
            val app=RecruitmentDb.query("select id from hr_application where tenant_id=? and application_id=? and archived=true and snapshot->'job'->>'title' like '%合成%' order by id desc limit 1",RecruitmentDb.scope).single()["id"].toString().toLong()
            val parent=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to app,"kind" to "screen","state" to "cancelled","sourceRevision" to 1,"idempotencyKey" to java.util.UUID.randomUUID().toString(),"payload" to "{}","availableAt" to RecruitmentDb.now()),RecruitmentDb.system)}.also{parents+=it}
            val formal=calls.start(agent,vid,kind,"application",app,1,parentId=parent,prompt="合成提示词",input=mapOf("text" to "合成输入"),model=model).also{ids+=it}
            assertTrue(calls.application(app).any{it["id"].toString()==formal.toString()})
            assertFalse(calls.application(app).single{it["id"].toString()==formal.toString()}.containsKey("promptSnapshot"))
            calls.stream(formal){emit->emit(mapOf("type" to "content","text" to "合成完整回复"));mapOf("usage" to mapOf("total_tokens" to 9))}
            calls.finish(formal,"succeeded",mapOf("usage" to mapOf("total_tokens" to 9),"latencyMs" to 23,"providerReference" to "synthetic-ref"),mapOf("report" to mapOf("summary" to "合成结果")))
            calls.failure(formal,IllegalStateException("late failure"))
            row=(calls.list(agent)["datas"] as List<Map<String,Any?>>).single{it["id"].toString()==formal.toString()}
            assertEquals("succeeded",row["state"]);assertEquals("23",row["latencyMs"].toString());assertNotNull(row["versionNo"])
            assertFalse(RecruitmentDb.encode(row).contains("must-not-leak"));assertEquals(mapOf("text" to "合成输入"),row["input"])
            assertTrue((agents.detail(agent)["calls"] as Map<*,*>)["total"].toString().toInt()>=2)
            val hidden=start();foreign=hidden
            RecruitmentDb.tx{db->RecruitmentDb.execute(db,"update hr_agent_step_execution set tenant_id=? where tenant_id=? and application_id=? and id=?",listOf("call_test_$hidden")+RecruitmentDb.scope+hidden)}
            assertFalse((calls.list(agent)["datas"] as List<Map<String,Any?>>).any{it["id"].toString()==hidden.toString()})
            assertEquals(404,assertFailsWith<ZZException>{calls.list(RecruitmentDb.id())}.code)
        }finally{
            RecruitmentDb.tx{db->
                foreign?.let{RecruitmentDb.execute(db,"delete from hr_agent_step_execution where tenant_id=? and application_id='hr' and id=?",listOf("call_test_$it",it))}
                for(id in ids)RecruitmentDb.execute(db,"delete from hr_agent_step_execution where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+id)
                for(id in parents)RecruitmentDb.execute(db,"delete from hr_ai_execution where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+id)
            }
            try{Solon.stopBlock()}finally{redis?.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
