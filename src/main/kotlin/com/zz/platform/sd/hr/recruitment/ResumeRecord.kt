package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.ai.ResumeSections
import com.zz.platform.sd.hr.job.JobRules
import java.math.BigDecimal

/** Nine business categories and independently queryable facts, with no inferred identity or experience years. */
object ResumeRecord {
    val parts=linkedMapOf("baseInfo" to "baseInfo","jobIntent" to "jobIntent","education" to "educationHistory","workExperience" to "workHistory","projects" to "projects","skills" to "skills","certificates" to "certificates","supplementary" to "supplementary","otherInfo" to "otherInfo")
    fun data(raw:Any?,output:Map<String,Any?> = emptyMap()):Map<String,Any?> {
        val supplied=raw?.let{it as? Map<*,*>?:JobRules.fail("简历分类资料必须为对象")}
        val source=supplied?.entries?.associate{it.key.toString() to it.value}?:output
        if(supplied!=null)JobRules.rejectUnknown(source,parts.keys)
        val base=if(source["baseInfo"] is Map<*,*>)RecruitmentDb.jsonMap(source["baseInfo"])else RecruitmentDb.jsonMap(source["profile"])+mapOf("phone" to (source["phone"]?:""),"email" to (source["email"]?:""))
        val legacy=RecruitmentDb.jsonMap(source["sections"])
        val eight=ResumeSections.names.keys.associateWith{key->source[key]?:when(key){"baseInfo"->base;"jobIntent","supplementary"->emptyMap<String,Any?>();else->if(key=="skills")(legacy[key] as? List<*>)?.map{RecruitmentDb.jsonMap(it)["text"].toString()}?:emptyList<String>()else (legacy[key] as? List<*>)?.map{mapOf("description" to RecruitmentDb.jsonMap(it)["text"])}?:emptyList<Any>()}}
        val checked=ResumeSections.validateFlat(eight)
        val extra=source["otherInfo"]?:emptyMap<String,Any?>()
        val validatedExtra=ResumeSections.validateFlat(eight+("supplementary" to extra))["supplementary"]
        val result=checked+("otherInfo" to validatedExtra)
        if(RecruitmentDb.encode(result).length>60000)JobRules.fail("简历分类资料超出长度限制")
        return result
    }
    fun confirmed(raw:Any?,output:Map<String,Any?>,name:String,phone:String):Map<String,Any?> {
        val result=data(raw,output).toMutableMap()
        result["baseInfo"]=RecruitmentDb.jsonMap(result["baseInfo"])+mapOf("name" to name,"phone" to phone)
        val fields=fields(result)
        val low=fields["salaryMin"] as? BigDecimal;val high=fields["salaryMax"] as? BigDecimal
        if(low!=null&&high!=null&&low>high)JobRules.fail("薪资下限不能高于上限")
        return result
    }
    private fun text(map:Map<String,Any?>,vararg keys:String)=keys.firstNotNullOfOrNull{key->map[key]?.let{value->when(value){is String->value.trim().takeIf{it.isNotBlank()};is Number->value.toString();is List<*>->value.filterIsInstance<String>().joinToString("、").takeIf{it.isNotBlank()};else->null}}}.orEmpty()
    private val degreeRank=mapOf("doctor" to 6,"博士" to 6,"博士研究生" to 6,"master" to 5,"硕士" to 5,"硕士研究生" to 5,"bachelor" to 4,"本科" to 4,"大学本科" to 4,"学士" to 4,"college" to 3,"大专" to 3,"专科" to 3)
    private fun amount(value:Any?,unit:String=""):BigDecimal? {
        if(value==null)return null
        val match=Regex("(?i)^\\s*(\\d+(?:\\.\\d+)?)\\s*(k|千|w|万)?\\s*(?:元)?\\s*$").matchEntire(value.toString())?:return null
        val factor=when(match.groupValues[2].ifBlank{unit}.lowercase()){ "k","千"->BigDecimal(1000);"w","万"->BigDecimal(10000);else->BigDecimal.ONE }
        val n=match.groupValues[1].toBigDecimal()*factor
        return n.takeIf{it<=BigDecimal("999999999999.99")&&it.stripTrailingZeros().scale()<=2}
    }
    fun fields(data:Map<String,Any?>):Map<String,Any?> {
        val base=RecruitmentDb.jsonMap(data["baseInfo"]);val intent=RecruitmentDb.jsonMap(data["jobIntent"])
        val education=(data["education"] as? List<*>)?.map{RecruitmentDb.jsonMap(it)}.orEmpty()
        val top=education.maxByOrNull{degreeRank[text(it,"degree","education","educationLevel","qualification").lowercase()]?:0}.orEmpty()
        val jobs=(data["workExperience"] as? List<*>)?.map{RecruitmentDb.jsonMap(it)}.orEmpty()
        val expectation=text(intent,"salaryExpectation","expectedSalary","salary")
        val range=Regex("(?i)(\\d+(?:\\.\\d+)?)\\s*(k|千|w|万)?\\s*[-~～至到—–]\\s*(\\d+(?:\\.\\d+)?)\\s*(k|千|w|万)?").find(expectation)
        val unit=text(intent,"salaryUnit","salaryPeriod","payPeriod").ifBlank{when{expectation.contains("年")->"年";expectation.contains("月")->"月";else->""}}
        val min=amount(intent["salaryMin"]?:intent["minSalary"]?:intent["salaryLower"])?:range?.let{amount(it.groupValues[1]+it.groupValues[2],it.groupValues[4])}
        val max=amount(intent["salaryMax"]?:intent["maxSalary"]?:intent["salaryUpper"])?:range?.let{amount(it.groupValues[3]+it.groupValues[4],it.groupValues[2])}
        val experience=text(base,"experience","workExperience","workingExperience","workYears","experienceYears","yearsOfExperience","workExperienceYears").ifBlank{jobs.joinToString("；"){listOf(text(it,"company","organization","employer"),text(it,"position","title","role"),listOf(text(it,"startDate","startTime"),text(it,"endDate","endTime")).filter{v->v.isNotBlank()}.joinToString("—")).filter{v->v.isNotBlank()}.joinToString(" / ")}.trim('；',' ')}
        return linkedMapOf("name" to text(base,"name"),"gender" to text(base,"gender","sex"),"phone" to text(base,"phone","mobile","telephone"),"education" to text(top,"degree","education","educationLevel","qualification"),"school" to text(top,"school","university","institution"),"major" to text(top,"major","fieldOfStudy","specialization"),"experience" to experience,"targetJob" to text(intent,"targetJob","position","job","desiredPosition","jobTitle","targetPosition","expectedPosition","expectedJob"),"location" to text(intent,"location","preferredLocation","locations","city","desiredLocation","expectedLocation","workLocation"),"salaryMin" to min,"salaryMax" to max,"salaryUnit" to unit)
    }
    fun storage(data:Map<String,Any?>,reviewed:Boolean=false):Map<String,Any?> {
        val values=parts.entries.associate{(key,column)->column to RecruitmentDb.encode(data[key])}.toMutableMap<String,Any?>()
        val f=fields(data)
        values.putAll(mapOf("resumeName" to f["name"],"gender" to f["gender"],"resumePhone" to f["phone"],"educationLevel" to f["education"],"school" to f["school"],"major" to f["major"],"workExperience" to f["experience"],"targetJob" to f["targetJob"],"intendedLocation" to f["location"],"salaryMin" to f["salaryMin"],"salaryMax" to f["salaryMax"],"salaryUnit" to f["salaryUnit"],"resumeReviewed" to reviewed))
        return values
    }
    val selectColumns=parts.values.joinToString(","){RecruitmentDb.snake(it)+"::text as "+RecruitmentDb.snake(it)}
    fun fromRow(row:Map<String,Any?>):Map<String,Any?> = parts.entries.associate{(key,column)->key to if(key in setOf("baseInfo","jobIntent","supplementary","otherInfo"))RecruitmentDb.jsonMap(row[column])else row[column]?.let{RecruitmentDb.json.readValue(it.toString(),List::class.java)}?:emptyList<Any>()}
    fun profile(data:Map<String,Any?>):Map<String,Any?> {
        val f=fields(data);val profile=mutableMapOf<String,Any?>("name" to f["name"])
        val degree=text(f,"education");val ranked=degreeRank[degree.lowercase()]
        if(ranked!=null)profile["education"]=when(ranked){6->"doctor";5->"master";4->"bachelor";else->"college"}
        if(text(f,"major").isNotBlank())profile["major"]=text(f,"major").take(200)
        profile["experience"]=text(f,"experience").take(4000)
        profile["skills"]=(data["skills"] as? List<*>)?.joinToString("、").orEmpty().take(2000)
        return profile
    }
    fun resumeText(data:Map<String,Any?>)=ResumeSections.resumeText(data)+"\n\n其它信息：\n"+RecruitmentDb.encode(data["otherInfo"])
}
