package com.zz.platform.sd.hr.recruitment

import cloud.tianai.captcha.application.TACBuilder
import cloud.tianai.captcha.application.ImageCaptchaApplication
import cloud.tianai.captcha.cache.CacheStore
import cloud.tianai.captcha.common.AnyMap
import cloud.tianai.captcha.resource.common.model.dto.Resource
import cloud.tianai.captcha.validator.impl.BasicCaptchaTrackValidator
import cloud.tianai.captcha.validator.common.model.dto.ImageCaptchaTrack
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component
import org.noear.solon.annotation.Destroy
import org.noear.solon.core.handle.Context
import org.redisson.api.RedissonClient
import org.redisson.client.codec.StringCodec
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.TimeUnit

object CandidateCaptchaRules {
    fun digest(value:String)=MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString(""){"%02x".format(it)}
    fun key(token:String)="hr:${RecruitmentDb.scope.joinToString(":")}:sms-slider:${digest(token)}"
    fun binding(phone:String,ip:String)=digest("$phone:$ip")
    fun engine(store:CacheStore,namespace:String):ImageCaptchaApplication=TACBuilder.builder().addDefaultTemplate()
        .addResource("SLIDER",Resource("classpath","META-INF/cut-image/resource/1.jpg"))
        .setValidator(BasicCaptchaTrackValidator()).setCacheStore(store)
        .prefix(namespace)
        .expire("default",120000L).build()
    fun track(raw:Any?,width:Int,height:Int,templateWidth:Int,templateHeight:Int):ImageCaptchaTrack {
        val input=raw as? Map<*,*>?:JobRules.fail("请完成滑块验证",400)
        if(input.size>12||input.keys.any{it !in setOf("bgImageWidth","bgImageHeight","templateImageWidth","templateImageHeight","startTime","stopTime","trackList")})JobRules.fail("滑块数据无效",400)
        fun number(value:Any?):Double=(value as? Number)?.toDouble()?.takeIf{it.isFinite()}?:JobRules.fail("滑块数据无效",400)
        if(number(input["bgImageWidth"])!=width.toDouble()||number(input["bgImageHeight"])!=height.toDouble()||number(input["templateImageWidth"])!=templateWidth.toDouble()||number(input["templateImageHeight"])!=templateHeight.toDouble())JobRules.fail("滑块尺寸已变化，请重试",400)
        val start=number(input["startTime"]);val stop=number(input["stopTime"])
        if(start<0||stop-start !in 300.0..120000.0)JobRules.fail("请拖动滑块完成验证",400)
        val points=input["trackList"] as? List<*>?:JobRules.fail("缺少滑动轨迹",400)
        if(points.size !in 10..600)JobRules.fail("请重新拖动滑块",400)
        var previous=-1.0
        val tracks=points.map{value->
            val point=value as? Map<*,*>?:JobRules.fail("滑动轨迹无效",400)
            if(point.keys.any{it !in setOf("x","y","t","type")})JobRules.fail("滑动轨迹无效",400)
            val x=number(point["x"]);val y=number(point["y"]);val time=number(point["t"]);val type=point["type"]?.toString()
            if(x !in -width.toDouble()..width.toDouble()||y !in -height.toDouble()..height.toDouble()||time<previous||time !in 0.0..(stop-start)||type !in setOf("down","move","up"))JobRules.fail("滑动轨迹无效",400)
            previous=time
            ImageCaptchaTrack.Track(x.toFloat(),y.toFloat(),time.toFloat(),type)
        }
        if(tracks.first().type!="down"||tracks.last().type!="up")JobRules.fail("请完整拖动滑块",400)
        return ImageCaptchaTrack().also{it.bgImageWidth=width;it.bgImageHeight=height;it.templateImageWidth=templateWidth;it.templateImageHeight=templateHeight;it.startTime=start.toLong();it.stopTime=stop.toLong();it.trackList=tracks}
    }
}

/** JSON contains trusted server-generated validation data only; no polymorphic deserialization. */
class CandidateCaptchaStore(private val redis:RedissonClient):CacheStore {
    override fun getCache(key:String):AnyMap?=decode(redis.getBucket<String>(key,StringCodec.INSTANCE).get())
    override fun getAndRemoveCache(key:String):AnyMap?=decode(redis.getBucket<String>(key,StringCodec.INSTANCE).getAndDelete())
    override fun setCache(key:String,data:AnyMap,expire:Long,timeUnit:TimeUnit):Boolean {redis.getBucket<String>(key,StringCodec.INSTANCE).set(RecruitmentDb.encode(data),Duration.ofMillis(timeUnit.toMillis(expire)));return true}
    override fun incr(key:String,delta:Long,expire:Long,timeUnit:TimeUnit):Long {val counter=redis.getAtomicLong(key);val n=counter.addAndGet(delta);if(n==delta)counter.expire(Duration.ofMillis(timeUnit.toMillis(expire)));return n}
    override fun getLong(key:String):Long=redis.getAtomicLong(key).get()
    override fun close(){}
    companion object {
        fun decode(value:String?):AnyMap?=value?.let{AnyMap(RecruitmentDb.jsonMap(it))}
    }
}

/** Both the phone/IP binding and the library's answer are consumed atomically in Redis. */
@Component
class CandidateCaptcha(private val redis:RedissonClient) {
    private val rng=SecureRandom()
    private val lazyEngine:Lazy<ImageCaptchaApplication> = lazy{CandidateCaptchaRules.engine(CandidateCaptchaStore(redis),"hr:${RecruitmentDb.scope.joinToString(":")}:sms-slider:tac")}
    private val engine:ImageCaptchaApplication by lazyEngine
    @Destroy fun close(){if(lazyEngine.isInitialized())engine.close()}
    fun issue(phone:String,ctx:Context):Map<String,Any?> {
        ctx.headerSet("Cache-Control","no-store")
        val ip=ctx.realIp().orEmpty();val rate="hr:${RecruitmentDb.scope.joinToString(":")}:sms-captcha-rate:${CandidateCaptchaRules.digest(ip)}"
        if(!redis.getBucket<String>("$rate:cooldown",StringCodec.INSTANCE).setIfAbsent("1",Duration.ofSeconds(3)))JobRules.fail("验证请求过于频繁，请稍后重试",429)
        val counter=redis.getAtomicLong("$rate:hour");val count=counter.incrementAndGet();if(count==1L)counter.expire(Duration.ofHours(1))
        if(count>60)JobRules.fail("验证请求已达上限，请稍后重试",429)
        val result=engine.generateCaptcha("SLIDER")
        if(!result.isSuccess||result.data==null)JobRules.fail("滑块暂不可用，请重试",503)
        val image=result.data
        val token=ByteArray(32).also(rng::nextBytes).let{Base64.getUrlEncoder().withoutPadding().encodeToString(it)}
        val meta=mapOf("id" to image.id,"binding" to CandidateCaptchaRules.binding(phone,ip),"width" to image.backgroundImageWidth,"height" to image.backgroundImageHeight,"templateWidth" to image.templateImageWidth,"templateHeight" to image.templateImageHeight)
        redis.getBucket<String>(CandidateCaptchaRules.key(token),StringCodec.INSTANCE).set(RecruitmentDb.encode(meta),Duration.ofMinutes(2))
        return mapOf("captchaId" to token,"type" to "SLIDER","backgroundImage" to image.backgroundImage,"templateImage" to image.templateImage,"backgroundImageWidth" to image.backgroundImageWidth,"backgroundImageHeight" to image.backgroundImageHeight,"templateImageWidth" to image.templateImageWidth,"templateImageHeight" to image.templateImageHeight,"expiresIn" to 120)
    }
    fun verify(input:Map<String,Any?>,phone:String,ctx:Context) {
        val token=RecruitmentRules.text(input,"captchaId",43,true)
        if(!Regex("[A-Za-z0-9_-]{43}").matches(token))JobRules.fail("滑块已失效，请刷新重试",400)
        val stored=redis.getBucket<String>(CandidateCaptchaRules.key(token),StringCodec.INSTANCE).getAndDelete()?:JobRules.fail("滑块已过期或已使用，请刷新重试",400)
        val meta=RecruitmentDb.jsonMap(stored)
        if(meta["binding"]!=CandidateCaptchaRules.binding(phone,ctx.realIp().orEmpty()))JobRules.fail("手机号或请求来源已变化，请重新验证",400)
        val track=CandidateCaptchaRules.track(input["captchaTrack"],(meta["width"] as Number).toInt(),(meta["height"] as Number).toInt(),(meta["templateWidth"] as Number).toInt(),(meta["templateHeight"] as Number).toInt())
        if(!engine.matching(meta["id"].toString(),track).isSuccess)JobRules.fail("滑块位置不正确，请刷新重试",400)
    }
}
