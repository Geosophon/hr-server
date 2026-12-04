package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.noear.solon.Solon
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class WechatIdentityDatabaseTest {
    @Test fun `identity mapping needs no phone and neither phones nor unionids merge candidates`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java));val ids=mutableSetOf<Long>()
        try{
            val service=Solon.context().getBean(WechatIdentity::class.java);val stamp=UUID.randomUUID().toString().replace("-","")
            val a=service.resolve("wxSyntheticApp1","synthetic_$stamp",null);ids+=a
            assertEquals(a,service.resolve("wxSyntheticApp1","synthetic_$stamp",null))
            val b=service.resolve("wxSyntheticApp1","another_$stamp","union_$stamp");ids+=b
            val c=service.resolve("wxSyntheticApp2","synthetic_$stamp","union_$stamp");ids+=c
            assertEquals(3,ids.size)
            RecruitmentDb.tx{db->ids.forEach{id->val row=RecruitmentDb.row(db,"hr_candidate",id,"id,phone");assertNull(row["phone"]);RecruitmentDb.update(db,"hr_candidate",id,mapOf("contactPhone" to "19900000000","contactStatus" to "self_confirmed"),RecruitmentDb.system)}}
            assertEquals(a,service.resolve("wxSyntheticApp1","synthetic_$stamp",null))
            val auth=Solon.context().getBean(CandidateAuth::class.java)
            fun state(expired:Boolean=false):Pair<String,String>{val value=auth.hash(auth.secret());val browser=auth.secret();RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_wechat_oauth_state",mapOf("stateHash" to auth.hash(value),"browserHash" to auth.hash(browser),"appid" to "wxSyntheticApp1","returnPath" to "/resume?jobId=123","expiresAt" to if(expired)RecruitmentDb.now().minusMinutes(1)else RecruitmentDb.now().plusMinutes(10)),RecruitmentDb.system)};return value to browser}
            val valid=state()
            assertFailsWith<com.zz.platform.sd.core.exception.ZZException>{service.consumeState("wxSyntheticApp1",valid.first,"wrong-browser")}
            assertFailsWith<com.zz.platform.sd.core.exception.ZZException>{service.consumeState("wxSyntheticApp2",valid.first,valid.second)}
            assertEquals("/resume?jobId=123",service.consumeState("wxSyntheticApp1",valid.first,valid.second))
            assertFailsWith<com.zz.platform.sd.core.exception.ZZException>{service.consumeState("wxSyntheticApp1",valid.first,valid.second)}
            val expired=state(true);assertFailsWith<com.zz.platform.sd.core.exception.ZZException>{service.consumeState("wxSyntheticApp1",expired.first,expired.second)}
            assertTrue(RecruitmentDb.query("select id from hr_candidate_session where tenant_id=? and application_id=? and candidate_id in (${ids.joinToString{"?"}})",RecruitmentDb.scope+ids.toList()).isEmpty(),"Identity test must not mint UI sessions")
        }finally{try{RecruitmentDb.tx{db->ids.forEach{id->RecruitmentDb.update(db,"hr_candidate",id,mapOf("status" to "archived"),RecruitmentDb.system)}}}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}
    }
}
