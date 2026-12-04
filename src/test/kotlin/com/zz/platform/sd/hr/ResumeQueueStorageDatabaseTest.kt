package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ResumeQueueStorageDatabaseTest {
    @Test fun `foreign files cannot be claimed and do not block local tasks`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val files=mutableListOf<Path>()
        try {
            IsolatedRecruitmentFixture().use {
                val parser=Solon.context().getBean(ResumeParsingService::class.java)
                val system=RecruitmentDb.system
                val cid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成存储队列测试","profile" to "{}","revision" to 1,"status" to "active"),system)}
                fun task(local:Boolean,state:String="pending"):Long {
                    val key=UUID.randomUUID().toString()
                    if(local){val path=Path.of(".local/private-assets",key).toAbsolutePath();Files.createDirectories(path.parent);Files.write(path,byteArrayOf(1));files.add(path)}
                    return RecruitmentDb.tx{db->
                        val aid=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to key,"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),system)
                        RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to cid,"assetId" to aid,"state" to state,"revision" to 1,"attempts" to 0,"leaseUntil" to if(state=="running")RecruitmentDb.now().minusMinutes(1)else null),system)
                    }
                }
                // More than one scan page of remote tasks must not starve local uploads.
                val foreign=(1..35).map{task(false)}
                val expired=task(false,"running")
                val local=task(true)
                assertNull(parser.claimNext(foreign.first()))
                assertNull(parser.claimNext(expired))
                assertEquals(local,JobRules.positiveId(parser.claimNext()?.get("id")))
                assertNull(parser.claimNext(local))
                for(id in foreign+expired){val row=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",id,"state,attempts");assertEquals(if(id==expired)"running"else"pending",row["state"]);assertEquals(0,row["attempts"])}
                val claimed=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",local,"state,attempts")
                assertEquals("running",claimed["state"]);assertEquals(1,claimed["attempts"])
                val grouped=task(true)
                val secondary=foreign.last()
                val groupKey=UUID.randomUUID().toString()
                RecruitmentDb.tx{db->
                    for((id,index) in listOf(grouped to 0,secondary to 1)){
                        val parse=RecruitmentDb.row(db,"hr_resume_parse",id,"asset_id")
                        RecruitmentDb.update(db,"hr_asset",JobRules.positiveId(parse["assetId"]),mapOf("uploadContext" to RecruitmentDb.encode(mapOf("imageGroup" to true,"offlineId" to "123456","pageIndex" to index,"pageCount" to 2)))+(if(index==1)mapOf("storageKey" to groupKey)else emptyMap()),system)
                    }
                }
                assertNull(parser.claimNext(grouped))
                assertEquals("pending",RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",grouped,"state")["state"])
                val restored=Path.of(".local/private-assets",groupKey).toAbsolutePath()
                Files.write(restored,byteArrayOf(1));files.add(restored)
                assertEquals(grouped,JobRules.positiveId(parser.claimNext(grouped)?.get("id")))
            }
        } finally {
            files.forEach{Files.deleteIfExists(it)}
            try{Solon.stopBlock()}finally{redis.shutdown(0,5,java.util.concurrent.TimeUnit.SECONDS)}
        }
    }
}
