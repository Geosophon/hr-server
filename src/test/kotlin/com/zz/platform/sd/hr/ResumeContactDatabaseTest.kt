package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.noear.solon.Solon
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ResumeContactDatabaseTest {
    @Test fun `name phone confirmation preserves raw resume without fabricating academic fields`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java));val ids=mutableListOf<Long>()
        try{
            val identity=Solon.context().getBean(WechatIdentity::class.java);val apps=Solon.context().getBean(ApplicationService::class.java)
            val id=identity.resolve("wxSyntheticContacts","synthetic_"+UUID.randomUUID().toString().replace("-",""),null);ids+=id
            val other=identity.resolve("wxSyntheticContacts","another_"+UUID.randomUUID().toString().replace("-",""),null);ids+=other
            val actor=RecruitmentDb.Actor(id,"合成联系方式","candidate")
            val fixture=RecruitmentDb.tx{db->val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to id,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),actor)
                val parse=RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to id,"assetId" to asset,"state" to "running","revision" to 1,"attempts" to 1),actor);asset to parse}
            val input=mapOf("assetId" to fixture.first,"parseId" to fixture.second,"parseRevision" to 1,"name" to "合成姓名","phone" to "19900000000","confirmed" to true)
            assertFails{apps.confirmResume(input,actor)}
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",fixture.second,mapOf("state" to "needs_review","output" to RecruitmentDb.encode(mapOf("profile" to mapOf("name" to "识别错误姓名"),"phone" to "19900000001","resumeText" to "合成原简历文字，保留用于后续岗位筛选"))),RecruitmentDb.system)}
            assertFails{apps.confirmResume(input,RecruitmentDb.Actor(other,"另一合成身份","candidate"))}
            assertFails{apps.confirmResume(input+("phone" to "wrong-number"),actor)}
            val result=apps.confirmResume(input,actor)
            assertEquals(true,apps.confirmResume(input,actor)["duplicate"])
            val profile=apps.profile(actor);assertEquals("合成姓名",profile["name"]);assertEquals("19900000000",profile["contactPhone"]);assertEquals("self_confirmed",profile["contactStatus"])
            val version=RecruitmentDb.query("select profile::text as profile,resume_text,contact_phone from hr_resume_version where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+result["id"].toString().toLong()).single()
            assertEquals(mapOf("name" to "合成姓名"),RecruitmentDb.jsonMap(version["profile"]))
            assertEquals("合成原简历文字，保留用于后续岗位筛选",version["resumeText"])
            assertNull(RecruitmentDb.row(RecruitmentDb.db(),"hr_candidate",id,"id,phone")["phone"])
        }finally{try{RecruitmentDb.tx{db->ids.forEach{id->RecruitmentDb.update(db,"hr_candidate",id,mapOf("status" to "archived"),RecruitmentDb.system)}}}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}
    }
}
