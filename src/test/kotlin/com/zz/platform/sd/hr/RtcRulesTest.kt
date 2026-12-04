package com.zz.platform.sd.hr
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.RtcProtocolAuth
import com.zz.platform.sd.core.exception.ZZException
import java.time.LocalDateTime
import java.util.Base64
import kotlin.test.*
class RtcRulesTest {
 @Test fun `browser signal address may differ from internal SDK and worker address`() {
   val internal="ws://127.0.0.1:7880"
   assertEquals(internal,LiveKitGateway.clientSignalUrl(internal,""))
   assertEquals(internal,LiveKitGateway.clientSignalUrl(internal,"   "))
   for(client in listOf("ws://192.168.250.21:7880","wss://rtc.example.test/rtc"))assertEquals(client,LiveKitGateway.clientSignalUrl(internal,client))
   assertEquals("http://127.0.0.1:7880",LiveKitGateway.serviceUrl(internal))
   for(client in listOf("http://192.168.250.21:7880","ws://user:secret@rtc.example.test","ws:///missing-host"))assertFailsWith<ZZException>{LiveKitGateway.clientSignalUrl(internal,client)}
 }
 @Test fun `RTC endpoints allow HTTP and WS on localhost LAN and domain hosts`() {
   for(host in listOf("localhost:7880","192.168.250.22:7880","rtc.example.test"))for(scheme in listOf("ws","wss")) {
     val signal="$scheme://$host/rtc"
     assertEquals(signal,LiveKitGateway.signalUrl(signal))
     assertEquals("${if(scheme=="ws")"http" else "https"}://$host/rtc",LiveKitGateway.serviceUrl(signal))
   }
   for(base in listOf("http://localhost:1239/hr/","http://192.168.250.22:1239/hr/","http://hr.example.test/hr/","https://hr.example.test/hr/"))assertEquals(base.trimEnd('/')+"/#/live-interview/123",LiveKitGateway.entryUrl(base,123))
   for(value in listOf("javascript:alert(1)","file:///tmp/rtc","https://rtc.example.test","ws://user:password@rtc.example.test","ws:///missing-host"))assertFailsWith<ZZException>{LiveKitGateway.signalUrl(value)}
   for(value in listOf("javascript:alert(1)","ftp://hr.example.test","http://user:password@hr.example.test","http://hr.example.test/?token=1","http://hr.example.test/#/route"))assertFailsWith<ZZException>{LiveKitGateway.entryUrl(value,123)}
 }
 @Test fun `real LiveKit service SDK can query rooms over HTTP`() {
   val server=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
   val received=java.util.concurrent.atomic.AtomicReference<String>()
   server.createContext("/twirp/livekit.RoomService/ListRooms") { exchange ->
     received.set(exchange.requestMethod)
     exchange.requestBody.use{it.readAllBytes()}
     val body=livekit.LivekitRoom.ListRoomsResponse.newBuilder().addRooms(livekit.LivekitModels.Room.newBuilder().setName("synthetic-room")).build().toByteArray()
     exchange.responseHeaders.set("Content-Type","application/protobuf")
     exchange.sendResponseHeaders(200,body.size.toLong())
     exchange.responseBody.use{it.write(body)}
   }
   server.start()
   try {
     val client=io.livekit.server.RoomServiceClient.create(LiveKitGateway.serviceUrl("ws://127.0.0.1:${server.address.port}"),"synthetic-key","x".repeat(40))
     val response=client.listRooms(emptyList()).execute()
     assertTrue(response.isSuccessful)
     assertEquals(listOf("synthetic-room"),response.body().orEmpty().map{it.name})
     assertEquals("POST",received.get())
   } finally {server.stop(0)}
 }
 @Test fun `old channels cannot receive RTC authorization`() {for(provider in listOf("wecom","tencent","manual")){assertFailsWith<ZZException>{RtcRules.readyAppointment(mapOf("mode" to "human","state" to "confirmed","meetingProvider" to provider))}}}
 @Test fun `cancelled and digital appointments cannot receive RTC tokens`() {for(a in listOf(mapOf("mode" to "digital","state" to "confirmed","meetingProvider" to "livekit"),mapOf("mode" to "human","state" to "cancelled","meetingProvider" to "livekit"))){assertFailsWith<ZZException>{RtcRules.readyAppointment(a)}}}
 @Test fun `join window rejects early and late clients`() {val start=LocalDateTime.of(2026,10,24,1,0);RtcRules.joinWindow(start,start.plusMinutes(30),start.minusMinutes(15));assertFailsWith<ZZException>{RtcRules.joinWindow(start,start.plusMinutes(30),start.minusMinutes(16))};assertFailsWith<ZZException>{RtcRules.joinWindow(start,start.plusMinutes(30),start.plusMinutes(61))}}
 @Test fun `local media tests may join before and after scheduled time without reopening closed sessions`() {
   val start=LocalDateTime.of(2026,10,26,2,15);val end=start.plusMinutes(30)
   for(environment in listOf("dev","test")) {
     val enforce=RtcRules.enforceScheduleWindow(environment,false);assertFalse(enforce)
     RtcRules.joinWindow(start,end,start.minusDays(2),enforce)
     RtcRules.joinWindow(start,end,end.plusHours(2),enforce)
     assertFailsWith<ZZException>{RtcRules.session(mapOf("state" to "ended"))}
     assertFailsWith<ZZException>{RtcRules.readyAppointment(mapOf("mode" to "human","state" to "cancelled","meetingProvider" to "livekit"))}
   }
 }
 @Test fun `schedule window remains enforced by default and outside explicit development profiles`() {
   val start=LocalDateTime.of(2026,10,26,2,15);val end=start.plusMinutes(30)
   for(environment in listOf("prod","production","staging","",null)) {
     val enforce=RtcRules.enforceScheduleWindow(environment,false);assertTrue(enforce)
     assertFailsWith<ZZException>{RtcRules.joinWindow(start,end,start.minusDays(2),enforce)}
   }
   for(environment in listOf("dev","test"))assertTrue(RtcRules.enforceScheduleWindow(environment))
 }
 @Test fun `ended sessions cannot reopen through business APIs`() {for(state in listOf("ending","ended","cancelled")){assertFailsWith<ZZException>{RtcRules.session(mapOf("state" to state))}}}
 @Test fun `photo scope and quota are enforced`() {RtcRules.captureAllowed(1,"1","active",2,3);assertFailsWith<ZZException>{RtcRules.captureAllowed(1,"2","active",0,3)};assertFailsWith<ZZException>{RtcRules.captureAllowed(1,"1","active",3,3)};assertFailsWith<ZZException>{RtcRules.captureAllowed(1,"1","ended",0,3)}}
 @Test fun `transcription revisions reject stale and conflicting events`() {RtcRules.segmentRevision(2,2,"hello","hello");RtcRules.segmentRevision(2,3,"hello","hello world");assertFailsWith<ZZException>{RtcRules.segmentRevision(2,1,"hello","hello")};assertFailsWith<ZZException>{RtcRules.segmentRevision(2,2,"hello","changed")}}
 @Test fun `signed machine requests bind nonce path timestamp and body`() {val key="x".repeat(32);val signature=RtcProtocolAuth.sign(key,123,"nonce-12345678901234","rtc/internal/event","{}")
   assertEquals("7d74dbf29d20766ae47b4940d8a299c21d05dfb376bbda871e5713f8a83e5853",signature)
   assertNotEquals(signature,RtcProtocolAuth.sign(key,123,"nonce-12345678901235","rtc/internal/event","{}"));assertNotEquals(signature,RtcProtocolAuth.sign(key,123,"nonce-12345678901234","rtc/internal/claim","{}"))}
 @Test fun `actual SDK mints short room-scoped non-recording participant tokens`() {val token=LiveKitGateway.mint("test-key","s".repeat(40),"opaque-room","opaque-person");val payload=RecruitmentDb.jsonMap(String(Base64.getUrlDecoder().decode(token.split('.')[1])));val video=RecruitmentDb.jsonMap(payload["video"]);assertEquals("opaque-room",video["room"]);assertEquals(false,video["roomRecord"]);assertTrue(video["roomAdmin"]!=true);assertEquals(false,video["canPublishData"]);assertEquals("opaque-person",payload["sub"]);val seconds=payload["exp"].toString().toLong()-java.time.Instant.now().epochSecond;assertTrue(seconds in 55..65)}
 @Test fun `transcription tokens cannot publish media`() {val token=LiveKitGateway.mint("test-key","s".repeat(40),"opaque-room","opaque-worker",true);val p=RecruitmentDb.jsonMap(String(Base64.getUrlDecoder().decode(token.split('.')[1])));val video=RecruitmentDb.jsonMap(p["video"]);assertEquals(false,video["canPublish"]);assertEquals(true,video["canSubscribe"])}
 @Test fun `LiveKit dispatch requires matching provider revision and explicit readiness`() {val a=mapOf("state" to "confirmed","mode" to "human","revision" to 3,"meetingProvider" to "livekit","meetingUrl" to "https://example.test/hr/#/live-interview/1");val t=mapOf("provider" to "livekit","state" to "ready","appointmentRevision" to 3,"meetingUrl" to a["meetingUrl"]);assertTrue(MeetingDispatchRules.valid(a,t));assertFalse(MeetingDispatchRules.valid(a,t+("provider" to "wecom")));assertFalse(MeetingDispatchRules.valid(a,t+("appointmentRevision" to 2)))}
 @Test fun `only precise RTC protocols bypass employee SSO and candidate routes keep candidate guards`() {
   val rtc=com.zz.platform.sd.hr.security.RtcProtocolAuth.paths
   val candidate=com.zz.platform.sd.hr.security.CandidateRoutes
   for((name,config) in EnvironmentConfigurationFixtures.configurations()) {
     val exclusions=generateSequence(0){it+1}.map{config.getProperty("zz.platform.sd.auth.sso-config.excludes[$it]")}.takeWhile{it!=null}.filterNotNull().toList()
     for(path in rtc+candidate.rtcMethods.map{"hr/h5/candidateRtc/$it"})assertTrue("/$path" in exclusions,"$name $path")
     assertFalse(exclusions.any{(it.contains("rtc",true)||it.contains("candidateRtc"))&&it.contains('*')})
   }
   for(method in candidate.rtcMethods) {
     assertTrue("hr/h5/candidateRtc/$method" in candidate.privatePaths)
     assertFalse("hr/h5/candidateRtc/$method" in candidate.publicPaths)
   }
   assertFalse(candidate.delegated("hr/h5/candidateRtc/transcripts"))
 }
}
