package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.apache.pdfbox.pdmodel.*
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Full parsing and durable queue path; synthetic documents/providers in a disposable schema only. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ScannedResumeParsingDatabaseTest {
    @org.junit.jupiter.api.Timeout(120)
    @Test fun `scanned and explicitly selected PDFs reach vision as ordered pages`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38118","--dubbo.protocol.port=22318","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.agent-queue.scope=fixture_scanned_pdf","--hr.mail-capture.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val received=CopyOnWriteArrayList<List<String>>();val failures=CopyOnWriteArrayList<Throwable>()
        val output=mapOf<String,Any?>("baseInfo" to mapOf("name" to "合成扫描候选人","phone" to "","email" to ""),"jobIntent" to emptyMap<String,Any?>(),"education" to emptyList<Any>(),"workExperience" to emptyList<Any>(),"projects" to emptyList<Any>(),"skills" to listOf("SQL"),"certificates" to emptyList<Any>(),"supplementary" to emptyMap<String,Any?>())
        server.createContext("/v1/chat/completions"){exchange->try{
            val request=LlmRules.json.readValue(exchange.requestBody,Map::class.java)
            val content=((request["messages"] as List<*>).last() as Map<*,*>)["content"]
            if(content is List<*>){
                val parts=content.map{it as Map<*,*>};received+=parts.map{it["type"].toString()}
                val images=parts.filter{it["type"]=="image_url"}
                if(images.isNotEmpty()){
                    assertEquals(2,images.size)
                    for((index,part) in images.withIndex()){
                        val uri=(part["image_url"] as Map<*,*>)["url"].toString();assertTrue(uri.startsWith("data:image/jpeg;base64,"))
                        val image=javax.imageio.ImageIO.read(Base64.getDecoder().decode(uri.substringAfter(',')).inputStream())
                        val pixel=java.awt.Color(image.getRGB(image.width/2,image.height/2))
                        assertTrue(if(index==0)pixel.red>200&&pixel.blue<30 else pixel.blue>200&&pixel.red<30)
                    }
                    val input=RecruitmentDb.jsonMap(parts.last()["text"]);assertEquals(2,RecruitmentDb.jsonMap(input["document"])["pageCount"]);assertEquals("rendered_images",input["inputMode"])
                }
            }else if(content is String&&content.contains("TEXT_LAYER_FIXTURE"))received+=listOf("text")
            exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
            val body="data: "+RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("index" to 0,"delta" to mapOf("content" to RecruitmentDb.encode(output)),"finish_reason" to null))))+"\n\ndata: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
            exchange.responseBody.use{it.write(body.toByteArray());it.flush()}
        }catch(e:Throwable){failures+=e}finally{exchange.close()}}
        server.start()
        val files=mutableListOf<Path>();val dispatcher=Executors.newSingleThreadScheduledExecutor()
        try{IsolatedRecruitmentFixture().use{
            Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
            val models=Solon.context().getBean(ModelService::class.java);val agents=Solon.context().getBean(AgentService::class.java)
            val parser=Solon.context().getBean(ResumeParsingService::class.java);val queue=Solon.context().getBean(AgentQueueService::class.java)
            try{
            dispatcher.scheduleWithFixedDelay({queue.runOnce()},0,100,TimeUnit.MILLISECONDS)
            val cid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成扫描PDF","profile" to "{}","revision" to 1,"status" to "active"),RecruitmentDb.system)}
            val bytes=ByteArrayOutputStream().also{out->PDDocument().use{doc->
                for(color in listOf(java.awt.Color.RED,java.awt.Color.BLUE)){val page=PDPage();doc.addPage(page);PDPageContentStream(doc,page).use{it.setNonStrokingColor(color);it.addRect(0f,0f,page.mediaBox.width,page.mediaBox.height);it.fill()}}
                doc.save(out)}}.toByteArray()
            var previousAgent:Map<String,Any?>?=null;var versionNo=0
            for((code,vision,pdfMode) in listOf(Triple("vision",true,"text"),Triple("native",false,"file"),Triple("unsupported",false,"text"),Triple("restricted",true,"file"),Triple("restricted_unsupported",false,"file"),Triple("locked",true,"file"))){
                val model=models.save(mapOf("code" to "scan_$code","name" to "合成扫描PDF模型","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "fixture-scan","authentication" to "none","imageInputEnabled" to vision,"pdfInputMode" to pdfMode),RecruitmentDb.system)
                val mid=JobRules.positiveId(model["id"]);assertEquals("succeeded",models.test(mapOf("id" to mid,"expectedRevision" to model["revision"]),RecruitmentDb.system)["lastTestState"])
                val agent=agents.save(mapOf("code" to "scan_parser","name" to "合成扫描解析","kind" to "parse","modelIds" to listOf(mid.toString()),"prompt" to AgentContracts.prompt("parse"))+(previousAgent?.let{mapOf("id" to it["id"],"expectedRevision" to it["revision"])}?:emptyMap()),RecruitmentDb.system)
                previousAgent=agent;versionNo++
                val aid=JobRules.positiveId(agent["id"])
                val vid=RecruitmentDb.tx{db->
                    val id=RecruitmentDb.insert(db,"hr_agent_version",mapOf("agentId" to aid,"versionNo" to versionNo,"kind" to "parse","prompt" to AgentContracts.prompt("parse"),"contractVersion" to "hr-ai-v1","modelId" to mid,"modelSnapshot" to RecruitmentDb.encode(models.internal(mid)),"publishedAt" to RecruitmentDb.now()),RecruitmentDb.system)
                    RecruitmentDb.update(db,"hr_agent",aid,mapOf("status" to "published","currentVersionId" to id),RecruitmentDb.system);id}
                val inputBytes=if(code.startsWith("restricted")||code=="locked"){
                    val protected=ByteArrayOutputStream()
                    org.apache.pdfbox.Loader.loadPDF(bytes).use{doc->
                        doc.protect(org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy("fixture-owner",if(code=="locked")"fixture-open"else"",org.apache.pdfbox.pdmodel.encryption.AccessPermission().apply{setCanExtractContent(false)}))
                        doc.save(protected)
                    }
                    protected.toByteArray()
                }else bytes
                val key=UUID.randomUUID().toString();val path=Path.of(".local/private-assets",key);Files.createDirectories(path.parent);Files.write(path,inputBytes);files.add(path)
                val checksum=java.security.MessageDigest.getInstance("SHA-256").digest(inputBytes).joinToString(""){"%02x".format(it)}
                val pid=RecruitmentDb.tx{db->val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "synthetic-scan.pdf","storageKey" to key,"mimeType" to "application/pdf","byteSize" to inputBytes.size,"sha256" to checksum,"status" to "validated"),RecruitmentDb.system)
                    RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to cid,"assetId" to asset,"agentVersionId" to vid,"state" to "pending","revision" to 1,"attempts" to 0),RecruitmentDb.system)}
                val before=received.size;parser.runOnce(pid)
                val result=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",pid,"state,output::text as output,parse_trace::text as parse_trace")
                assertTrue(failures.isEmpty(),failures.toString())
                if(code=="locked"){
                    assertEquals("needs_manual",result["state"]);assertEquals(before,received.size)
                    assertTrue(RecruitmentDb.jsonMap(result["parseTrace"])["message"].toString().contains("打开密码"))
                    val detail=parser.detail(pid,RecruitmentDb.Actor(cid,"合成候选人","candidate"))
                    assertEquals("PDF_PASSWORD_REQUIRED",detail["errorCode"])
                    assertTrue(detail["message"].toString().contains("打开密码"))
                }else if(code.endsWith("unsupported")){
                    assertEquals("blocked",result["state"]);assertEquals(before,received.size)
                    assertTrue(RecruitmentDb.jsonMap(result["parseTrace"])["message"].toString().contains(if(code=="unsupported")"扫描PDF"else"转图"))
                }else{
                    assertEquals("needs_review",result["state"],RecruitmentDb.jsonMap(result["parseTrace"])["message"].toString());assertEquals(before+1,received.size)
                    assertEquals(if(vision)listOf("image_url","image_url","text")else listOf("file","text"),received.last())
                    val parsed=RecruitmentDb.jsonMap(result["output"]);assertEquals(true,parsed["requiresHumanReview"]);assertEquals(output["baseInfo"],parsed["baseInfo"])
                }
                if(code=="vision"){
                    val textPdf=ByteArrayOutputStream().also{out->org.apache.pdfbox.Loader.loadPDF(bytes).use{doc->
                        val font=PDType1Font(Standard14Fonts.FontName.HELVETICA)
                        for(page in doc.pages)PDPageContentStream(doc,page,PDPageContentStream.AppendMode.APPEND,true,true).use{
                            it.beginText();it.setFont(font,12f);it.newLineAtOffset(30f,50f);it.showText("TEXT_LAYER_FIXTURE");it.endText()
                        }
                        doc.save(out)
                    }}.toByteArray()
                    Files.write(path,textPdf)
                    val textChecksum=java.security.MessageDigest.getInstance("SHA-256").digest(textPdf).joinToString(""){"%02x".format(it)}
                    val assetId=JobRules.positiveId(RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",pid,"asset_id")["assetId"])
                    val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
                    val root=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
                    val offline=Solon.context().getBean(OfflineResumeService::class.java)
                    val offlineId=RecruitmentDb.tx{db->
                        RecruitmentDb.update(db,"hr_asset",assetId,mapOf("sha256" to textChecksum,"byteSize" to textPdf.size),RecruitmentDb.system)
                        RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to cid,"assetId" to assetId,"parseId" to pid,"source" to "合成测试","fileName" to "synthetic-scan.pdf","importKey" to key,"state" to "awaiting_review","revision" to 1),root)
                    }
                    var record=offline.detail(offlineId,root)
                    for(force in listOf(true,false)){
                        val previous=RecruitmentDb.jsonMap(record["parse"])
                        val retry=mapOf("id" to offlineId,"expectedRevision" to record["revision"],"parseId" to pid,"parseRevision" to previous["revision"])
                        offline.parse(if(force)retry+("forcePdfImages" to true)else retry,root)
                        val count=received.size
                        parser.runOnce(pid)
                        record=offline.detail(offlineId,root)
                        assertTrue(failures.isEmpty(),failures.toString())
                        assertEquals("needs_review",RecruitmentDb.jsonMap(record["parse"])["state"])
                        assertEquals(count+1,received.size)
                        assertEquals(if(force)listOf("image_url","image_url","text")else listOf("text"),received.last())
                    }
                }
            }
            }finally{dispatcher.shutdownNow();assertTrue(dispatcher.awaitTermination(10,TimeUnit.SECONDS));queue.close()}
        }}finally{
            dispatcher.shutdownNow();dispatcher.awaitTermination(10,TimeUnit.SECONDS);files.forEach{Files.deleteIfExists(it)};server.stop(0)
            try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
