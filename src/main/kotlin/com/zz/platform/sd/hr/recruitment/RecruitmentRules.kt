package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import java.net.URI
import java.time.LocalDateTime

object RecruitmentRules {
    fun humanScore(value:Any?):java.math.BigDecimal {
        val raw=if(value is Number||value is String)value.toString()else ""
        val score=raw.takeIf{it.length<=40}?.toBigDecimalOrNull()
        if(score==null||score<java.math.BigDecimal.ZERO||score>java.math.BigDecimal.TEN||score.stripTrailingZeros().scale()>1)JobRules.fail("评分须为0–10分，最多1位小数",400)
        return score
    }
    fun canRecommend(state:Any?,latestConclusion:Any?=null):Boolean = JobRecommendationRules.canRecommend(state,latestConclusion)
    fun canRunAi(state:Any?,kind:Any?,latestConclusion:Any?=null):Boolean = if(kind=="recommend")canRecommend(state,latestConclusion)else state !in terminal
    val terminal=setOf("withdrawn","closed","hired","not_hired")
    fun text(input:Map<String,Any?>,key:String,max:Int,required:Boolean=false):String {
        val raw=input[key];if(raw!=null && raw !is String)JobRules.fail("$key 格式错误",400)
        val value=raw?.toString()?.trim().orEmpty();if(value.length>max || required&&value.isBlank())JobRules.fail("$key 不能为空或超出长度限制",400);return value
    }
    fun profile(input:Map<String,Any?>):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("name","education","major","studentType","graduationYear","experience","skills","summary"))
        val data=input.mapValues{(_,v)->v?.toString()?.trim()?:""}
        text(input,"name",80,true);text(input,"major",200);text(input,"experience",4000);text(input,"skills",2000);text(input,"summary",4000)
        if(data["education"] !in JobRules.educations || data["studentType"] !in setOf("campus","social"))JobRules.fail("学历或应届/社招类型不合法",400)
        val year=JobRules.integer(input["graduationYear"],"毕业年份",1950,java.time.Year.now().value+10)
        return data+("graduationYear" to year)
    }
    fun checkRevision(row:Map<String,Any?>,input:Map<String,Any?>,subject:String="记录") = JobRules.checkRevision(row,JobRules.revision(input),subject)
    fun interval(start:LocalDateTime,end:LocalDateTime){if(end<=start || java.time.Duration.between(start,end).toMinutes() !in 15..180)JobRules.fail("面试时长应为15–180分钟",400)}
    fun meetingLink(value:String):String = meetingAddress(value,false)
    private fun meetingAddress(value:String,allowWecom:Boolean):String {
        val uri=try{URI(value)}catch(e:Exception){JobRules.fail("会议链接无效",400)}
        val host=uri.host?.lowercase()
        val meetingHost=host in setOf("meeting.tencent.com","wemeet.tencent.com","wemeet.qq.com")
        val wecomMeeting=allowWecom && host=="work.weixin.qq.com" && Regex("/webapp/tm/[A-Za-z0-9_-]+").matches(uri.rawPath.orEmpty())
        if(value.length>1000 || !uri.scheme.equals("https",ignoreCase=true) || !(meetingHost||wecomMeeting) || uri.userInfo!=null || uri.port !in setOf(-1,443))JobRules.fail("请填写有效HTTPS会议链接",400)
        return value
    }
    fun meetingInvitationLink(value:String):String {
        if(value.length>10000)JobRules.fail("会议邀请文字超出长度限制",400)
        // Match complete URL tokens so an allowed host inside another URL is never selected.
        val links=Regex("https?://[^\\s<>\"'`\\u0080-\\uFFFF]+",RegexOption.IGNORE_CASE).findAll(value).mapNotNull{match->
            val link=match.value.trimEnd('.',',',';',')',']','}')
            try{meetingAddress(link,true)}catch(e:com.zz.platform.sd.core.exception.ZZException){null}
        }.distinct().toList()
        if(links.isEmpty())JobRules.fail("请粘贴包含有效HTTPS腾讯会议或企业微信会议链接的邀请文字",400)
        if(links.size>1)JobRules.fail("邀请文字中包含多个会议链接，请只保留本次面试的链接",400)
        return links.single()
    }
    fun report(input:Map<String,Any?>,evidence:Set<String>):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("recommendation","score","summary","evidence","missing","dimensions","conclusion","dimensionReasons","strengths","gaps"))
        if(input["recommendation"] !in setOf("recommend_pass","recommend_review","insufficient"))JobRules.fail("报告建议格式错误",400)
        if(input.containsKey("conclusion")&&input["conclusion"] !in InterviewFlow.conclusions)JobRules.fail("面试结论须为通过、拒绝或下一轮面试",400)
        val score=input["score"]?.toString()?.toDoubleOrNull()
        if(input["score"]!=null && (score==null || !score.isFinite() || score !in 0.0..100.0) || input["recommendation"]=="recommend_pass" && score==null)JobRules.fail("评分须为0–100的有效数值",400)
        text(input,"summary",12000,true)
        val refs=input["evidence"] as? List<*>?:if(input["evidence"]==null)emptyList<Any>()else JobRules.fail("报告证据格式无效",400)
        if(refs.size>100 || refs.any{it !is String || it !in evidence} || score!=null && refs.isEmpty())JobRules.fail("报告证据不可追溯",400)
        val dimensions=input["dimensions"] as? Map<*,*>?:if(input["dimensions"]==null)emptyMap<String,Any>()else JobRules.fail("评分维度格式无效",400)
        if(dimensions.keys.any{it !in setOf("professional","practice","problemSolving","communication")} || dimensions.values.any{val value=it?.toString()?.toDoubleOrNull();value==null || !value.isFinite() || value !in 0.0..100.0})JobRules.fail("维度必须为岗位能力及0–100数值",400)
        if(input.containsKey("dimensionReasons")){
            val reasons=input["dimensionReasons"] as? Map<*,*>?:JobRules.fail("维度评价格式无效",400)
            if(reasons.keys!=dimensions.keys || reasons.values.any{it !is String || it.isBlank() || it.length>100})JobRules.fail("维度评价须对应全部已评分维度，每项1–100字",400)
        }
        if(input.containsKey("strengths")!=input.containsKey("gaps"))JobRules.fail("主要得失分项须同时提供",400)
        for(key in listOf("strengths","gaps"))if(input.containsKey(key)){
            val points=input[key] as? List<*>?:JobRules.fail("主要得失分项须为字符串数组",400)
            if(points.size>2 || points.any{it !is String || it.isBlank() || it.length>100} || points.map{it.toString().trim()}.distinct().size!=points.size)JobRules.fail("主要得失分项各最多2点，每点1–100字且不重复",400)
            if(points.isNotEmpty() && refs.isEmpty())JobRules.fail("主要得失分项缺少可追溯证据",400)
        }
        val missing=input["missing"] as? List<*>?:if(input["missing"]==null)emptyList<Any>()else JobRules.fail("缺失信息格式无效",400)
        if(missing.size>50 || missing.any{it !is String || it.length>300})JobRules.fail("缺失信息格式无效",400)
        return input+("score" to score)
    }
    fun filename(name:String):String {
        if(name.length !in 1..180 || name.any{it=='/'||it=='\\'||it=='\r'||it=='\n'||it=='\u0000'})JobRules.fail("文件名无效",400)
        return name
    }
}
