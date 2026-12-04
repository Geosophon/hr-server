package com.zz.platform.sd.hr.offer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime

object OfferRules {
    val labels=mapOf("draft" to "草稿","sent" to "待回复","accepted" to "已接受","declined" to "已拒绝","expired" to "已过期","revoked" to "已撤销")
    val applicationLabels=mapOf("offer_pending" to "待发 Offer","offer_sent" to "Offer 待回复","offer_accepted" to "已接受 Offer（待入职）","offer_declined" to "Offer 已拒绝","offer_expired" to "Offer 已过期","offer_revoked" to "Offer 已撤销")
    val fields=setOf("company","department","position","location","salary","currency","salaryPeriod","salaryNote","startDate","expiresAt","contactName","contactPhone","body","documentJson","contentFormat","templateVersionId","attachmentIds")
    val variables=linkedMapOf("candidateName" to "候选人姓名","company" to "录用主体","department" to "部门","position" to "录用岗位","location" to "工作地点","salary" to "薪资","currency" to "币种","salaryPeriod" to "薪资周期","salaryNote" to "薪资说明","startDate" to "预计入职日期","expiresAt" to "回复截止时间","contactName" to "联系人","contactPhone" to "联系电话")
    private val placeholder=Regex("\\{\\{\\s*([A-Za-z][A-Za-z0-9]*)\\s*}}")
    fun amount(value:Any?):String {
        val raw=value?.toString().orEmpty().trim()
        if(!Regex("[0-9]{1,10}(\\.[0-9]{1,2})?").matches(raw))JobRules.fail("薪资须为正数，最多两位小数",400)
        val result=BigDecimal(raw)
        if(result<=BigDecimal.ZERO)JobRules.fail("薪资须大于0",400)
        return result.stripTrailingZeros().toPlainString()
    }
    fun template(content:String):List<String> {
        if(content.isBlank()||content.length>30000)JobRules.fail("正文不能为空或超过30000字",400)
        val names=placeholder.findAll(content).map{it.groupValues[1]}.distinct().toList()
        if(names.any{it !in variables} || placeholder.replace(content,"").contains("{{") || placeholder.replace(content,"").contains("}}"))JobRules.fail("正文含未知或格式错误的变量",400)
        return names
    }
    fun render(content:String,values:Map<String,Any?>,complete:Boolean):String {
        template(content)
        return placeholder.replace(content){match->val key=match.groupValues[1];val raw=values[key]?.toString().orEmpty()
            if(complete&&raw.isBlank())JobRules.fail("请补齐${variables[key]}",400)
            when(key){"salaryPeriod"->when(raw){"monthly"->"月薪";"yearly"->"年薪";else->raw};"expiresAt"->if(raw.isBlank())"〔${variables[key]}〕" else RecruitmentDb.instant(raw).plusHours(8).toString().replace('T',' ')+"（北京时间）";else->raw.ifBlank{"〔${variables[key]}〕"}}
        }
    }
    fun data(input:Map<String,Any?>,complete:Boolean=false,now:LocalDateTime=RecruitmentDb.now()):Map<String,Any?> {
        JobRules.rejectUnknown(input,fields)
        val result=linkedMapOf<String,Any?>()
        val document=input["documentJson"]?.let{OfferDocument.read(it)}
        val source=if(document==null)input else input+("body" to OfferDocument.text(document))
        for(field in fields-setOf("salary","templateVersionId","attachmentIds","documentJson","contentFormat"))result[field]=RecruitmentRules.text(source,field,if(field=="body")30000 else if(field=="salaryNote")2000 else 300,complete&&field in setOf("company","department","position","location","currency","salaryPeriod","startDate","expiresAt","contactName","contactPhone","body"))
        val salary=input["salary"]?.toString()?.trim().orEmpty();result["salary"]=if(salary.isBlank()&&!complete)""else amount(salary)
        if(result["currency"].toString().isNotBlank()&&!Regex("[A-Z]{3}").matches(result["currency"].toString()))JobRules.fail("币种须为三位大写代码，如 CNY",400)
        if(result["salaryPeriod"].toString().isNotBlank()&&result["salaryPeriod"] !in setOf("monthly","yearly"))JobRules.fail("请选择月薪或年薪",400)
        if(result["startDate"].toString().isNotBlank()){val date=try{LocalDate.parse(result["startDate"].toString())}catch(e:Exception){JobRules.fail("入职日期格式无效",400)};if(complete&&date<now.plusHours(8).toLocalDate())JobRules.fail("入职日期不能早于今天",400)}
        if(result["expiresAt"].toString().isNotBlank()&&complete&&RecruitmentDb.instant(result["expiresAt"])<=now)JobRules.fail("回复截止时间须在未来",400)
        if(document!=null){
            result["documentJson"]=document;result["contentFormat"]=OfferDocument.FORMAT;result["body"]=OfferDocument.text(document)
        }else if(input["contentFormat"]!=null&&input["contentFormat"]!="plain")JobRules.fail("文书格式无效",400)
        if(result["body"].toString().isNotBlank())template(result["body"].toString())
        result["templateVersionId"]=input["templateVersionId"]?.takeIf{it.toString().isNotBlank()}?.let{JobRules.positiveId(it).toString()}
        val assets=input["attachmentIds"]?:emptyList<Any>()
        if(assets !is List<*>||assets.size>10)JobRules.fail("文书附件最多10份",400)
        result["attachmentIds"]=assets.map{JobRules.positiveId(it).toString()}.distinct()
        return result
    }
    fun effective(state:Any?,expiresAt:Any?,now:LocalDateTime=RecruitmentDb.now()):String = if(state=="sent"&&expiresAt!=null&&RecruitmentDb.instant(expiresAt)<=now)"expired"else state.toString()
    fun responseAllowed(state:Any?,expiresAt:Any?,now:LocalDateTime=RecruitmentDb.now()) {
        if(effective(state,expiresAt,now)!="sent")JobRules.fail("Offer 已回复、过期或撤销，请查看最新版本",409)
    }
}
