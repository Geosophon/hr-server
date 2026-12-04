package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.ApplicationDedup
import com.zz.platform.sd.hr.recruitment.ResumeChecksums
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.data.param.ConfigStore
import org.anyline.service.AnylineService
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Execute through the real framework prepare hooks and JDBC driver in an empty disposable schema. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApplicationDedupBindingTest {
    private var isolated:IsolatedRecruitmentFixture?=null
    @BeforeAll fun start() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38133","--dubbo.protocol.port=22333","--solon.env=test","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.mail-capture.enabled=false","--hr.meeting.enabled=false","--hr.livekit.enabled=false","--hr.rtcTranscription.enabled=false"))
        isolated=IsolatedRecruitmentFixture()
    }
    @AfterAll fun stop() {
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try{isolated?.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
    }
    private fun capture(block:(AnylineService<*>)->Unit):List<List<Any?>> {
        val actual=RecruitmentDb.db()
        val bound=mutableListOf<List<Any?>>()
        val db=Proxy.newProxyInstance(AnylineService::class.java.classLoader,arrayOf(AnylineService::class.java)){_,method,args->
            check(method.name=="selects"){"Unexpected database call: ${method.name}"}
            val sql=args[0] as String
            val values=(args[1] as ConfigStore).values().toList()
            assertEquals(sql.count{it=='?'},values.size,"Every placeholder must have a supplied parameter")
            bound+=values
            // This call exercises the framework's prepare interceptors and actual JDBC binding.
            try{method.invoke(actual,*args)}catch(e:InvocationTargetException){throw e.targetException}
        } as AnylineService<*>
        block(db)
        return bound
    }
    @Test fun `whole document queries bind tenant hash and both exclusion forms`() {
        val a=ResumeChecksums.sha256("synthetic-a".toByteArray())
        val b=ResumeChecksums.sha256("synthetic-b".toByteArray())
        for(pages in listOf(listOf(a),listOf(a,b))){
            val bound=capture{db->
                assertFalse(ResumeChecksums.exists(db,pages))
                assertFalse(ResumeChecksums.exists(db,pages,excludeId=11))
                assertFalse(ResumeChecksums.exists(db,pages,excludeAssetId=22))
                assertFalse(ResumeChecksums.exists(db,pages,excludeId=11,excludeAssetId=22))
            }
            assertEquals(listOf(listOf("zz","hr",a),listOf("zz","hr",a,"11"),listOf("zz","hr",a,22L),listOf("zz","hr",a,"11",22L)),bound)
        }
    }
    @Test fun `person queries bind the rolling window and optional normalized checked phone`() {
        val now=LocalDateTime.parse("2026-10-26T01:02:03")
        val bound=capture{db->
            assertFalse(ApplicationDedup.recent(db,31,null,now))
            assertFalse(ApplicationDedup.recent(db,31,"+86 13900000001",now))
        }
        assertEquals(5,bound[0].size);assertEquals(6,bound[1].size)
        assertEquals("13900000001",bound[1].last())
    }
}
