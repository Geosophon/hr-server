package com.zz.platform.sd.hr

import cloud.tianai.captcha.cache.CacheStore
import cloud.tianai.captcha.common.AnyMap
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.*
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.*

class CandidateCaptchaRulesTest {
    private class Store:CacheStore {
        val values=mutableMapOf<String,Pair<String,Long>>()
        var now=0L
        override fun getCache(key:String):AnyMap?=values[key]?.takeIf{it.second>now}?.let{CandidateCaptchaStore.decode(it.first)}
        override fun getAndRemoveCache(key:String):AnyMap?=getCache(key).also{values.remove(key)}
        override fun setCache(key:String,data:AnyMap,expire:Long,timeUnit:TimeUnit):Boolean{values[key]=RecruitmentDb.encode(data) to (now+timeUnit.toMillis(expire));return true}
        override fun incr(key:String,delta:Long,expire:Long,timeUnit:TimeUnit)=delta
        override fun getLong(key:String)=0L
        override fun close(){}
    }
    private fun input(x:Double,width:Int,height:Int,templateWidth:Int,templateHeight:Int):Map<String,Any?> = mapOf(
        "bgImageWidth" to width,"bgImageHeight" to height,"templateImageWidth" to templateWidth,"templateImageHeight" to templateHeight,"startTime" to 1000L,"stopTime" to 2200L,
        "trackList" to (0..24).map{i->mapOf("x" to x*i/24,"y" to kotlin.math.sin(i.toDouble())*2,"t" to i*50,"type" to when(i){0->"down";24->"up";else->"move"})})
    @Test fun `generated raster challenge verifies across instances and cannot replay`(){
        val store=Store();val first=CandidateCaptchaRules.engine(store,"hr:test:slider");val second=CandidateCaptchaRules.engine(store,"hr:test:slider")
        try{
            val response=first.generateCaptcha("SLIDER");assertTrue(response.isSuccess)
            val image=response.data
            assertTrue(image.backgroundImage.startsWith("data:image/"));assertTrue(image.templateImage.startsWith("data:image/"))
            val secret=CandidateCaptchaStore.decode(store.values.values.single().first)!!
            val x=secret.getFloat("percentage").toDouble()*image.backgroundImageWidth
            java.nio.file.Files.writeString(java.nio.file.Path.of("target/slider-preview.json"),RecruitmentDb.encode(mapOf("captchaId" to "a".repeat(43),"type" to "SLIDER","backgroundImage" to image.backgroundImage,"templateImage" to image.templateImage,"backgroundImageWidth" to image.backgroundImageWidth,"backgroundImageHeight" to image.backgroundImageHeight,"templateImageWidth" to image.templateImageWidth,"templateImageHeight" to image.templateImageHeight,"testSolution" to x)))
            val track=CandidateCaptchaRules.track(input(x,image.backgroundImageWidth,image.backgroundImageHeight,image.templateImageWidth,image.templateImageHeight),image.backgroundImageWidth,image.backgroundImageHeight,image.templateImageWidth,image.templateImageHeight)
            assertTrue(second.matching(image.id,track).isSuccess)
            assertFalse(first.matching(image.id,track).isSuccess)
        }finally{first.close();second.close()}
    }
    @Test fun `wrong solution and expired challenge are rejected`(){
        val store=Store();val engine=CandidateCaptchaRules.engine(store,"hr:test:slider")
        try{
            val image=engine.generateCaptcha("SLIDER").data
            val secret=CandidateCaptchaStore.decode(store.values.values.single().first)!!
            val correct=secret.getFloat("percentage").toDouble()*image.backgroundImageWidth
            val wrong=if(correct>image.backgroundImageWidth/2)30.0 else image.backgroundImageWidth-30.0
            val raw=input(wrong,image.backgroundImageWidth,image.backgroundImageHeight,image.templateImageWidth,image.templateImageHeight)
            val track=CandidateCaptchaRules.track(raw,image.backgroundImageWidth,image.backgroundImageHeight,image.templateImageWidth,image.templateImageHeight)
            assertFalse(engine.matching(image.id,track).isSuccess)
            assertFalse(engine.matching(image.id,track).isSuccess)
            val expired=engine.generateCaptcha("SLIDER").data;store.now=Duration.ofMinutes(2).toMillis()+1
            assertFalse(engine.matching(expired.id,track).isSuccess)
        }finally{engine.close()}
    }
    @Test fun `client cannot resize forge or flood trajectory and bindings change with phone or IP`(){
        val valid=input(180.0,600,360,110,360)
        assertNotNull(CandidateCaptchaRules.track(valid,600,360,110,360))
        for(change in listOf(mapOf("bgImageWidth" to 300),mapOf("stopTime" to 1050),mapOf("trackList" to emptyList<Any>()),mapOf("trackList" to List(601){mapOf("x" to 0,"y" to 0,"t" to 0,"type" to "move")}),mapOf("answer" to 180)))
            assertFailsWith<ZZException>{CandidateCaptchaRules.track(valid+change,600,360,110,360)}
        val badPoints=listOf(mapOf("x" to Double.NaN,"y" to 0,"t" to 0,"type" to "down"))+((valid["trackList"] as List<*>).drop(1))
        assertFailsWith<ZZException>{CandidateCaptchaRules.track(valid+("trackList" to badPoints),600,360,110,360)}
        assertNotEquals(CandidateCaptchaRules.binding("19900000001","127.0.0.1"),CandidateCaptchaRules.binding("19900000002","127.0.0.1"))
        assertNotEquals(CandidateCaptchaRules.binding("19900000001","127.0.0.1"),CandidateCaptchaRules.binding("19900000001","127.0.0.2"))
    }
}
