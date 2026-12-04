package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.core.exception.ZZException
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ResumeParsingDatabaseTest {
    @Test fun `published parser reads actual PDF and screenshots and leaves contact confirmation to candidate`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0);val pdfCalls=AtomicInteger();val imageCalls=AtomicInteger()
        server.createContext("/v1/chat/completions"){exchange->try{
            val request=LlmRules.json.readValue(exchange.requestBody.readAllBytes(),Map::class.java)
            val user=((request["messages"] as List<*>).last() as Map<*,*>)["content"]
            val input:Map<*,*> = if(user is String)LlmRules.json.readValue(user,Map::class.java)else{
                val parts=user as List<*>
                val first=parts.first() as Map<*,*>
                when(first["type"]){
                    "file"->{val file=first["file"] as Map<*,*>;val bytes=Base64.getDecoder().decode(file["file_data"].toString().substringAfter(','));assertTrue(bytes.copyOfRange(0,5).contentEquals("%PDF-".toByteArray()));pdfCalls.incrementAndGet()}
                    "image_url"->{val uri=(first["image_url"] as Map<*,*>)["url"].toString();assertTrue(uri.startsWith("data:image/png;base64,"));assertTrue(javax.imageio.ImageIO.read(Base64.getDecoder().decode(uri.substringAfter(',')).inputStream())!=null);imageCalls.incrementAndGet()}
                    else->error("Wrong media contract")
                }
                LlmRules.json.readValue((parts.last() as Map<*,*>)["text"].toString(),Map::class.java)
            }
            val output:Map<String,Any?> = if(input["purpose"]=="synthetic_connection_test")mapOf("ok" to true)else{
                val instructions=((request["messages"] as List<*>).first() as Map<*,*>)["content"].toString()
                assertTrue(instructions.contains("baseInfo"));assertFalse(instructions.contains("不提取学历"))
                mapOf("baseInfo" to mapOf("name" to "","phone" to "19900000001","email" to ""),"jobIntent" to emptyMap<String,Any?>(),"education" to listOf(mapOf("school" to "Synthetic University","degree" to "Bachelor")),"workExperience" to emptyList<Any>(),"projects" to emptyList<Any>(),"skills" to listOf("SQL"),"certificates" to emptyList<Any>(),"supplementary" to emptyMap<String,Any?>())
            }
            if(request["stream"]==true){
                exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
                exchange.responseBody.use{it.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"connected\"},\"finish_reason\":null}]}\n\n".toByteArray());it.flush()};return@createContext
            }
            val body=LlmRules.json.writeValueAsBytes(mapOf("choices" to listOf(mapOf("finish_reason" to "stop","message" to mapOf("content" to LlmRules.json.writeValueAsString(output))))))
            exchange.responseHeaders.add("Content-Type","application/json");exchange.sendResponseHeaders(200,body.size.toLong());exchange.responseBody.use{it.write(body)}
        }finally{exchange.close()}};server.start()
        Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
        val models=Solon.context().getBean(ModelService::class.java);val agents=Solon.context().getBean(AgentService::class.java)
        val parser=Solon.context().getBean(ResumeParsingService::class.java);val applications=Solon.context().getBean(ApplicationService::class.java)
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val system=RecruitmentDb.system;val stamp=System.currentTimeMillis();val files=mutableListOf<Path>();val assetIds=mutableListOf<Long>()
        var original:Map<String,Any?>?=null;var modelId:Long?=null;var candidateId:Long?=null
        try {
            assertTrue(RecruitmentDb.query("select id from hr_resume_parse where tenant_id=? and application_id=? and state in ('pending','running')",RecruitmentDb.scope).isEmpty(),"Only isolated synthetic tasks may run in this test")
            val model=models.save(mapOf("code" to "test_media_$stamp","name" to "合成文档fixture（未用于招聘）","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "synthetic-media","authentication" to "none","pdfInputMode" to "file","imageInputEnabled" to true),system)
            val mid=model["id"].toString().toLong();modelId=mid;assertEquals("succeeded",models.test(mapOf("id" to mid,"expectedRevision" to 1),system)["lastTestState"])
            val aid=RecruitmentDb.query("select id from hr_agent where tenant_id=? and application_id=? and kind='parse'",RecruitmentDb.scope).single()["id"].toString().toLong()
            val old=agents.row(aid);assertNull(old["currentVersionId"],"Do not change an already configured real parser");original=old
            val draft=agents.save(old.filterKeys{it in setOf("id","code","name","kind","description","modelId","prompt")}+mapOf("modelId" to mid,"prompt" to AgentContracts.prompt("parse"),"expectedRevision" to old["revision"]),system)
            assertEquals("succeeded",agents.test(mapOf("id" to aid,"expectedRevision" to draft["revision"]),system)["lastTestState"])
            val published=agents.publish(mapOf("id" to aid,"expectedRevision" to draft["revision"]),system)
            val cid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to "199"+stamp.toString().takeLast(8),"name" to "合成解析测试","profile" to RecruitmentDb.encode(mapOf("name" to "合成解析测试","education" to "bachelor","major" to "计算机","studentType" to "campus","graduationYear" to 2026)),"revision" to 1,"status" to "active"),system)};candidateId=cid
            val actor=RecruitmentDb.Actor(cid,"合成解析测试","candidate")
            val originalLoginPhone=RecruitmentDb.row(RecruitmentDb.db(),"hr_candidate",cid,"id,phone")["phone"]
            for(extension in listOf("pdf","png")){
                val bytes=requireNotNull(javaClass.getResourceAsStream("/hr-ai-fixtures/synthetic-resume.$extension")).use{it.readAllBytes()}
                val key=UUID.randomUUID().toString();val path=Path.of(".local/private-assets",key).toAbsolutePath();Files.createDirectories(path.parent);Files.write(path,bytes);files.add(path)
                val assetId=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "synthetic.$extension","storageKey" to key,"mimeType" to AssetService.validateBytes(extension,bytes),"byteSize" to bytes.size,"sha256" to java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)},"status" to "validated"),actor)};assetIds+=assetId
                val task=parser.enqueue(mapOf("assetId" to assetId),actor);val taskId=task["id"].toString().toLong()
                assertEquals(403,assertFailsWith<ZZException>{parser.detail(taskId,RecruitmentDb.Actor(cid+1,"另一个合成账号","candidate"))}.code)
                assertEquals(task["id"],parser.enqueue(mapOf("assetId" to assetId),actor)["id"])
                parser.runOnce();val result=parser.detail(taskId,actor);assertEquals("needs_review",result["state"])
                val parsed=result["result"] as Map<*,*>;assertEquals("19900000001",(parsed["baseInfo"] as Map<*,*>)["phone"]);assertEquals(true,parsed["requiresHumanReview"]);assertEquals(ResumeSections.names.keys,parsed.keys.filter{it in ResumeSections.names}.toSet());assertEquals("model_structured_resume",parsed["resumeTextSource"]);assertTrue(parsed["resumeText"].toString().contains("Synthetic University"));assertFalse(parsed.containsKey("sections"));assertFalse(parsed.containsKey("profile"))
                assertNull(RecruitmentDb.row(RecruitmentDb.db(),"hr_candidate",cid,"id,contact_phone")["contactPhone"].takeIf{extension=="pdf"})
                assertFailsWith<ZZException>{applications.saveResume(mapOf("assetId" to assetId,"confirmed" to true,"contactPhone" to "19900000001","contactConfirmed" to false),actor)}
                applications.saveResume(mapOf("assetId" to assetId,"confirmed" to true,"contactPhone" to "19900000001","contactConfirmed" to true,"parseId" to taskId,"parseRevision" to result["revision"],"resumeText" to parsed["resumeText"]),actor)
                val contact=RecruitmentDb.row(RecruitmentDb.db(),"hr_candidate",cid,"id,phone,contact_phone,contact_status");assertEquals("self_confirmed",contact["contactStatus"]);assertEquals(originalLoginPhone,contact["phone"])
            }
            assertTrue(pdfCalls.get()>=2);assertTrue(imageCalls.get()>=2)
            assertEquals(published["currentVersionId"],RecruitmentDb.query("select agent_version_id from hr_resume_parse where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+cid).first()["agentVersionId"])
        } finally {
            try{RecruitmentDb.tx{db->
                original?.let{row->val aid=row["id"].toString().toLong();val max=RecruitmentDb.query(db,"select coalesce(max(version_no),0) as n from hr_agent_version where tenant_id=? and application_id=? and agent_id=?",RecruitmentDb.scope+aid).single()["n"].toString().toInt()
                    RecruitmentDb.update(db,"hr_agent",aid,row.filterKeys{it!="id"}.mapValues{(k,v)->if(k in setOf("modelId","currentVersionId"))v?.toString()?.toLong()else v}+("versionNo" to max),system)}
                modelId?.let{RecruitmentDb.update(db,"hr_llm_model",it,mapOf("status" to "disabled","credentialRef" to null),system)}
                candidateId?.let{RecruitmentDb.update(db,"hr_candidate",it,mapOf("status" to "test_archived"),system)}
                assetIds.forEach{RecruitmentDb.update(db,"hr_asset",it,mapOf("status" to "test_archived"),system)}
            }}finally{files.forEach{Files.deleteIfExists(it)};server.stop(0);try{Solon.stopBlock()}finally{redis.shutdown(0,5,java.util.concurrent.TimeUnit.SECONDS)}}
        }
    }
}
