package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import io.livekit.server.*
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import java.net.URI
import java.util.Date
import java.util.concurrent.TimeUnit

@Component
class LiveKitGateway {
    private fun setting(name:String)=Solon.cfg().get("hr.livekit.$name").orEmpty()
    fun ready()=Solon.cfg().getBool("hr.livekit.enabled",false) && listOf("url","api-key","api-secret","candidate-entry","employee-entry","mobile-entry").all{setting(it).isNotBlank()}
    fun required() { if(!ready())JobRules.fail("系统视频面试未配置或未启用",503) }
    fun enforceScheduleWindow()=RtcRules.enforceScheduleWindow(Solon.cfg().env(),Solon.cfg().getBool("hr.livekit.enforce-schedule-window",true))
    fun url():String { required();return signalUrl(setting("url")) }
    fun clientUrl():String { required();return clientSignalUrl(setting("url"),setting("client-url")) }
    fun entry(kind:String,id:Any?):String = entryUrl(setting("$kind-entry"),id)
    private fun rooms():RoomServiceClient { required();return RoomServiceClient.create(serviceUrl(url()),setting("api-key"),setting("api-secret"),false,java.util.function.Consumer{it.connectTimeout(8,TimeUnit.SECONDS).callTimeout(15,TimeUnit.SECONDS)}) }
    fun ensure(room:String) {
        val found=rooms().listRooms(listOf(room)).execute()
        if(!found.isSuccessful)JobRules.fail("视频房间状态暂不可用",502)
        if(found.body().orEmpty().none{it.name==room}){val made=rooms().createRoom(room,300,12).execute();if(!made.isSuccessful)JobRules.fail("视频房间准备未确认，请重试核查",502)}
    }
    fun remove(room:String,identity:String) { val r=rooms().removeParticipant(room,identity).execute();if(!r.isSuccessful && r.code()!=404)JobRules.fail("移出结果待核查",502) }
    fun participants(room:String):List<livekit.LivekitModels.ParticipantInfo> {val r=rooms().listParticipants(room).execute();if(r.code()==404)return emptyList();if(!r.isSuccessful)JobRules.fail("参与者状态暂不可用",502);return r.body().orEmpty()}
    fun close(room:String) { val r=rooms().deleteRoom(room).execute();if(!r.isSuccessful && r.code()!=404)JobRules.fail("房间清理结果待核查",502) }
    fun token(room:String,identity:String,subscriber:Boolean=false):String {
        required()
        return mint(setting("api-key"),setting("api-secret"),room,identity,subscriber)
    }
    companion object {
    internal fun clientSignalUrl(internal:String,client:String):String = signalUrl(client.ifBlank{internal})
    internal fun signalUrl(value:String):String {
        val uri=try{URI(value)}catch(_:Exception){JobRules.fail("视频服务地址无效",503)}
        if(uri.scheme?.lowercase() !in setOf("ws","wss") || uri.host.isNullOrBlank() || uri.userInfo!=null)JobRules.fail("请配置有效的WS或WSS视频服务地址",503)
        return uri.toString()
    }
    internal fun serviceUrl(value:String):String {
        val uri=URI(signalUrl(value))
        return (if(uri.scheme.equals("ws",true))"http" else "https")+":"+uri.rawSchemeSpecificPart
    }
    internal fun entryUrl(value:String,id:Any?):String {
        val base=value.trimEnd('/')
        val uri=try{URI(base)}catch(_:Exception){JobRules.fail("面试入口配置无效",503)}
        if(uri.scheme?.lowercase() !in setOf("http","https") || uri.host.isNullOrBlank() || uri.userInfo!=null || uri.fragment!=null || uri.query!=null)JobRules.fail("请配置有效的HTTP或HTTPS面试页面入口",503)
        return "$base/#/live-interview/$id"
    }
    internal fun mint(key:String,secret:String,room:String,identity:String,subscriber:Boolean=false):String = AccessToken(key,secret).apply {
            this.identity=identity
            expiration=Date(System.currentTimeMillis()+60000)
            addGrants(RoomJoin(true),RoomName(room),CanSubscribe(true),CanPublish(!subscriber),CanPublishData(false),CanUpdateOwnMetadata(false),RoomRecord(false))
            if(subscriber)addGrants(Hidden(true))
            if(!subscriber)addGrants(CanPublishSources(listOf("camera","microphone","screen_share","screen_share_audio")))
        }.toJwt()
    }
    fun webhook(body:String,authorization:String)=WebhookReceiver(setting("api-key"),setting("api-secret")).receive(body,authorization)
}
