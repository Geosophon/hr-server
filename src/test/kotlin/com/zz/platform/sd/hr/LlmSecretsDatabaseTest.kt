package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.anyline.service.AnylineService
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.net.InetSocketAddress
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class LlmSecretsDatabaseTest {
    @Test fun `shared encrypted credentials survive service reconstruction local file removal rotation and rollback`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38116","--dubbo.protocol.port=22316","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.agent-queue.scope=fixture_encrypted_credentials","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture()
        val emptyDirectory=Files.createTempDirectory("hr-no-local-keys-")
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val oldSecret="synthetic-db-key-one";val nextSecret="synthetic-db-key-two"
        var expectedSecret=oldSecret;var requests=0
        server.createContext("/v1/chat/completions"){exchange->try{
            assertEquals("Bearer $expectedSecret",exchange.requestHeaders.getFirst("Authorization"));requests++
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
            exchange.responseBody.use{it.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"connected\"},\"finish_reason\":null}]}\n\n".toByteArray());it.flush()}
        }finally{exchange.close()}}
        server.start()
        Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
        Solon.cfg().put("hr.llm.credentials-dir",emptyDirectory.resolve("never-created").toString())
        val secrets=Solon.context().getBean(LlmSecrets::class.java);val models=Solon.context().getBean(ModelService::class.java)
        try{
            fun count()=RecruitmentDb.query("select count(*) as n from hr_llm_credential").single()["n"].toString().toInt()
            val settings=mapOf("code" to "encrypted_fixture","name" to "数据库加密凭据合成模型","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "synthetic","authentication" to "bearer")
            var model=models.save(settings+mapOf("keyAction" to "replace","secret" to oldSecret),RecruitmentDb.system)
            val id=JobRules.positiveId(model["id"]);val oldRef=models.internal(id)["credentialRef"].toString()
            assertEquals(1,count());assertEquals(true,model["credentialConfigured"])
            assertEquals(oldSecret,LlmSecrets().get(oldRef),"A fresh service instance reads the same shared database")
            assertFalse(Files.exists(emptyDirectory.resolve("never-created")),"Runtime must neither read nor write the former vault")
            val stored=RecruitmentDb.query("select cipher_text,key_id,encryption_format from hr_llm_credential where reference=?",listOf(oldRef)).single()
            val ciphertext=stored["cipherText"].toString();assertNotEquals(oldSecret,ciphertext);assertFalse(ciphertext.contains(oldSecret))
            assertEquals(LlmCredentialPayload.FORMAT,stored["encryptionFormat"])
            assertEquals(Solon.cfg().get("zz.platform.sd.auth.ext-login.credential-key-id","env-v1"),stored["keyId"],"Runtime and migration use the same canonical key version")
            val reads=AtomicInteger();val delegate=RecruitmentDb.db()
            val countedDb=Proxy.newProxyInstance(AnylineService::class.java.classLoader,arrayOf(AnylineService::class.java)){_,method,args->
                if(method.name=="selects")reads.incrementAndGet()
                try{method.invoke(delegate,*(args?:emptyArray()))}catch(e:InvocationTargetException){throw e.targetException}
            } as AnylineService<*>
            val cached=LlmSecrets();val pool=Executors.newFixedThreadPool(8);val gate=CountDownLatch(1)
            try{
                val calls=(1..12).map{pool.submit(Callable{gate.await();cached.get(oldRef,countedDb)})}
                gate.countDown();calls.forEach{assertEquals(oldSecret,it.get(15,TimeUnit.SECONDS))}
                assertEquals(1,reads.get(),"Concurrent first reads load and decrypt the credential once")
                assertTrue(cached.configured(oldRef,countedDb));assertEquals(1,reads.get(),"A warm credential also avoids the existence query")
                cached.clearCache();assertEquals(oldSecret,cached.get(oldRef,countedDb));assertEquals(2,reads.get())
            }finally{pool.shutdownNow()}
            val public=RecruitmentDb.encode(models.detail(id));assertFalse(public.contains(oldSecret));assertFalse(public.contains(ciphertext));assertFalse(public.contains(oldRef))
            assertEquals("succeeded",models.test(mapOf("id" to id,"expectedRevision" to model["revision"]),RecruitmentDb.system)["lastTestState"]);assertEquals(1,requests)
            RecruitmentDb.tx{db->RecruitmentDb.execute(db,"update hr_llm_credential set key_id='wrong-key-version' where reference=?",listOf(oldRef))}
            assertEquals(oldSecret,secrets.get(oldRef),"A warm credential is served from memory")
            assertEquals(409,assertFailsWith<ZZException>{models.save(settings+mapOf("id" to id,"expectedRevision" to 999999,"keyAction" to "keep"),RecruitmentDb.system)}.code)
            assertEquals(oldSecret,secrets.get(oldRef),"Rejected saves leave the cache intact")
            model=models.save(settings+mapOf("id" to id,"expectedRevision" to model["revision"],"keyAction" to "keep","timeoutSeconds" to 60),RecruitmentDb.system)
            assertEquals(oldRef,models.internal(id)["credentialRef"]);assertEquals(1,count())
            assertEquals(503,assertFailsWith<ZZException>{secrets.get(oldRef)}.code,"Saving other model settings clears the cache after commit")
            RecruitmentDb.tx{db->RecruitmentDb.execute(db,"update hr_llm_credential set key_id=? where reference=?",listOf(stored["keyId"],oldRef))}
            assertEquals(oldSecret,secrets.get(oldRef),"Read failures must not be cached")
            model=models.save(settings+mapOf("id" to id,"expectedRevision" to model["revision"],"keyAction" to "replace","secret" to nextSecret),RecruitmentDb.system)
            val nextRef=models.internal(id)["credentialRef"].toString();assertNotEquals(oldRef,nextRef);assertEquals(2,count())
            RecruitmentDb.tx{db->RecruitmentDb.execute(db,"update hr_llm_credential set key_id='wrong-key-version' where reference=?",listOf(oldRef))}
            assertEquals(503,assertFailsWith<ZZException>{secrets.get(oldRef)}.code,"Replacing a key evicts the previous cached reference")
            RecruitmentDb.tx{db->RecruitmentDb.execute(db,"update hr_llm_credential set key_id=? where reference=?",listOf(stored["keyId"],oldRef))}
            assertEquals(oldSecret,secrets.get(oldRef));assertEquals(nextSecret,LlmSecrets().get(nextRef))
            expectedSecret=nextSecret;assertEquals("succeeded",models.test(mapOf("id" to id,"expectedRevision" to model["revision"]),RecruitmentDb.system)["lastTestState"]);assertEquals(2,requests)
            // Copying valid ciphertext to another row must fail its authenticated reference binding.
            RecruitmentDb.tx{db->RecruitmentDb.execute(db,"update hr_llm_credential set cipher_text=? where reference=?",listOf(ciphertext,nextRef))}
            secrets.clearCache()
            assertEquals(503,assertFailsWith<ZZException>{secrets.get(nextRef)}.code)
            RecruitmentDb.tx{db->RecruitmentDb.execute(db,"update hr_llm_credential set key_id='wrong-key-version' where reference=?",listOf(oldRef))}
            assertEquals(503,assertFailsWith<ZZException>{secrets.get(oldRef)}.code)
            val before=count()
            assertEquals(500,assertFailsWith<ZZException>{RecruitmentDb.tx{db->secrets.store("synthetic-rollback",db);throw IllegalStateException("synthetic rollback")}}.code)
            assertEquals(before,count(),"Credential and model saves share the caller's transaction")
            RecruitmentDb.tx{db->RecruitmentDb.execute(db,"update hr_llm_credential set key_id=? where reference=?",listOf(stored["keyId"],oldRef))}
            assertEquals(oldSecret,secrets.get(oldRef))
            model=models.save(settings+mapOf("id" to id,"expectedRevision" to model["revision"],"keyAction" to "clear"),RecruitmentDb.system)
            assertEquals(false,model["credentialConfigured"]);assertNull(models.internal(id)["credentialRef"]);assertEquals(2,count())
            RecruitmentDb.tx{db->RecruitmentDb.execute(db,"update hr_llm_credential set key_id='wrong-key-version' where reference=?",listOf(oldRef))}
            assertEquals(503,assertFailsWith<ZZException>{secrets.get(oldRef)}.code,"Clearing a model key clears the memory cache")
            assertNull(secrets.get(UUID.randomUUID().toString()))
        }finally{
            server.stop(0);Files.deleteIfExists(emptyDirectory)
            try{fixture.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
