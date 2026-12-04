package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import com.zz.platform.sd.core.processor.ConditionProcessor
import org.anyline.data.param.ConfigBuilder
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ApplicationSourceDatabaseTest {
    @Test fun `collector follows intake channel and original scoped source for new and historical applications`() {
        org.anyline.util.ConfigTable.IS_LOG_SQL_PARAM=false
        org.anyline.util.ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38112","--dubbo.protocol.port=22312","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try {
            RecruitmentDb.tx { db ->
                RecruitmentDb.execute(db,"create temporary table hr_application (id bigint,tenant_id text,application_id text,snapshot jsonb,founder_name text) on commit drop",emptyList())
                RecruitmentDb.execute(db,"create temporary table hr_offline_resume (id bigint,tenant_id text,application_id text,application_record_id bigint,archived boolean,founder_name text) on commit drop",emptyList())
                RecruitmentDb.execute(db,"create temporary table hr_mail_connection (id bigint,tenant_id text,application_id text,name text) on commit drop",emptyList())
                RecruitmentDb.execute(db,"insert into hr_mail_connection values (10,'zz','hr','当前招聘邮箱'),(20,'foreign','hr','其他租户邮箱'),(30,'zz','foreign','其他应用邮箱')",emptyList())
                RecruitmentDb.execute(db,"insert into hr_offline_resume values (101,'zz','hr',1,false,'原收录用户'),(102,'zz','hr',2,false,'历史收录用户'),(103,'zz','hr',8,true,'已归档原收录用户'),(104,'foreign','hr',9,false,'其他租户用户'),(105,'zz','foreign',10,false,'其他应用用户')",emptyList())
                fun application(id:Int,snapshot:Map<String,Any?>) {
                    RecruitmentDb.execute(db,"insert into hr_application values (?,'zz','hr',?::jsonb,'后续核对用户')",listOf(id,RecruitmentDb.encode(snapshot)))
                }
                fun email(connection:Any,name:String?=null,address:String="saved@example.test")=mapOf(
                    "sourceType" to "email",
                    "intakeMetadata" to mapOf("connectionId" to connection,"mailboxName" to name,"mailboxAddress" to address)
                )
                application(1,mapOf("sourceType" to "offline","offlineResumeId" to "101","collectorName" to "已保存原收录用户"))
                application(2,mapOf("source" to "offline","offlineResumeId" to "102"))
                application(3,email("10","收录时邮箱名称"))
                application(4,email("10"))
                application(5,mapOf("sourceType" to "wechat"))
                application(6,emptyMap())
                application(7,mapOf("source" to "offline","intakeMetadata" to mapOf("collectionChannel" to "email","connectionId" to "10")))
                application(8,mapOf("sourceType" to "offline","offlineResumeId" to "103"))
                application(9,mapOf("sourceType" to "offline","offlineResumeId" to "104"))
                application(10,mapOf("sourceType" to "offline","offlineResumeId" to "105"))
                application(11,email("20"))
                application(12,email("30"))
                application(13,email("invalid-id"))
                application(14,email("9999999999999999999999999999999",name=" ",address=" "))
                RecruitmentDb.execute(db,"insert into hr_application values (15,'foreign','hr',?::jsonb,'其他租户用户'),(16,'zz','foreign',?::jsonb,'其他应用用户')",List(2) { RecruitmentDb.encode(email("10","当前招聘邮箱")) })
                val config=ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
                val collector=config["joins"]["cols"].single { it.asText().endsWith(" as collector_name") }.asText()
                val offline=config["joins"]["joins"].single { it["alias"].asText()=="offline" }
                val rows=RecruitmentDb.query(db,"select t1.id,$collector from hr_application t1 left join hr_offline_resume offline on ${offline["conditions"].asText()} where t1.tenant_id=? and t1.application_id=? order by t1.id",RecruitmentDb.scope)
                assertEquals(listOf(
                    "已保存原收录用户","历史收录用户","收录时邮箱名称","当前招聘邮箱","投递人","投递人","当前招聘邮箱",
                    "已归档原收录用户","后续核对用户","后续核对用户","saved@example.test","saved@example.test","saved@example.test","—"
                ),rows.map { it["collectorName"] })
                val filters=config["conditions"]["items"].filter { it["key"].asText() in setOf("collectorName","sourceType") }
                val scope=listOf(
                    mapOf("var" to "t1.tenant_id","values" to listOf("zz")),
                    mapOf("var" to "t1.application_id","values" to listOf("hr"))
                )
                fun filtered(value:Any?,source:String?=null):List<Int> {
                    val processor=ConditionProcessor(ObjectMapper().writeValueAsString(mapOf("conditions" to mapOf("items" to filters+scope))))
                    processor.setValue("collectorName",RecruitmentRules.text(mapOf("collectorName" to value),"collectorName",120))
                    if(source!=null)processor.setValue("sourceType",source)
                    return db.selects("select t1.id from hr_application t1 left join hr_offline_resume offline on ${offline["conditions"].asText()}",ConfigBuilder.build(processor.encode())).map { it.getInt("id") }.sorted()
                }
                assertEquals((1..14).toList(),filtered(null))
                assertEquals((1..14).toList(),filtered("  "))
                assertEquals(listOf(1,8),filtered("原收录"))
                assertEquals(listOf(2),filtered("历史收录"))
                assertEquals(listOf(3,4,7),filtered("邮箱"))
                assertEquals(listOf(4,7),filtered("  当前招聘  "))
                assertEquals(listOf(11,12,13),filtered("example"))
                assertEquals(listOf(5,6),filtered("投递人"))
                assertEquals(listOf(4,7),filtered("当前招聘","email"))
                assertEquals(emptyList(),filtered("当前招聘","offline"))
                assertEquals(listOf(5,6),filtered("投递人","wechat"))
                assertEquals(emptyList(),filtered("投递人' or 1=1 --"))
                assertEquals(emptyList(),filtered("不存在的收录人"))
            }
        } finally {
            try { Solon.stopBlock() } finally { redis.shutdown(0,5,TimeUnit.SECONDS) }
        }
    }
}
