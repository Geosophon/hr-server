package com.zz.platform.sd.hr.job

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.db.getSysDb
import org.noear.solon.annotation.Component

data class JobRegion(val code:String,val name:String,val parentCode:String,val level:String)

/** Codes are checked against the platform dictionary, including parent relationships. */
object JobLocations {
    private val json=ObjectMapper()
    fun normalize(raw:String,regions:List<JobRegion>):Pair<String,String> {
        val groups=try{json.readTree(raw.ifBlank{"[]"})}catch(_:Exception){JobRules.fail("工作地点地区格式无效")}
        if(!groups.isArray||groups.size()>31)JobRules.fail("工作地点地区格式无效")
        val index=regions.associateBy{it.code};val provinces=mutableSetOf<String>();val titles=mutableListOf<String>()
        val clean=mutableListOf<Map<String,Any>>()
        fun codes(node:com.fasterxml.jackson.databind.JsonNode):List<String> {
            if(!node.isArray||node.size()>500||node.any{!it.isTextual})JobRules.fail("工作地点地区编码格式无效")
            val values=node.map{it.asText()};if(values.distinct().size!=values.size)JobRules.fail("工作地点地区不可重复")
            return values
        }
        for(group in groups){
            if(!group.isObject||group.fieldNames().asSequence().toSet()!=setOf("provinceCode","cityCodes","countyCodes"))JobRules.fail("工作地点地区字段无效")
            val p=group["provinceCode"]?.takeIf{it.isTextual}?.asText()?.let{index[it]}?:JobRules.fail("请选择有效省份")
            if(p.level!="1"||!provinces.add(p.code))JobRules.fail("工作地点省份无效或重复")
            val cities=codes(group["cityCodes"]);val counties=codes(group["countyCodes"])
            if(cities.isEmpty())JobRules.fail("每个省份至少选择一个市")
            if(cities.any{index[it]?.let{r->r.level!="2"||r.parentCode!=p.code}!=false})JobRules.fail("所选市不属于当前省份")
            if(counties.any{index[it]?.let{r->r.level!="3"||r.parentCode !in cities}!=false})JobRules.fail("所选县不属于已选城市")
            for(code in cities){
                val city=index.getValue(code);val selected=counties.map{index.getValue(it)}.filter{it.parentCode==code}
                val cityTitle=if(city.name in setOf("市辖区","县"))p.name else p.name+" / "+city.name
                titles.add(cityTitle+if(selected.isEmpty())"" else " / "+selected.joinToString("、"){it.name})
            }
            clean.add(mapOf("provinceCode" to p.code,"cityCodes" to cities,"countyCodes" to counties))
        }
        val title=titles.joinToString("；")
        if(title.length>1000)JobRules.fail("所选工作地点过多，请减少区县数量")
        return json.writeValueAsString(clean) to title
    }
}

@Component
class JobRegionService {
    @Volatile private var cached:Pair<Long,List<JobRegion>>?=null
    fun regions():List<JobRegion> {
        cached?.takeIf{System.currentTimeMillis()-it.first<600000}?.let{return it.second}
        val result=getSysDb().selects("select distinct trim(code) as code,name,trim(parent_code) as parent_code,level from zz_region where level in ('1','2','3') order by code").map{
            JobRegion(it["code"].toString(),it["name"].toString(),it["parent_code"].toString(),it["level"].toString())
        }.filterNot{it.level=="3"&&it.name=="市辖区"}
        if(result.none{it.level=="1"}||result.none{it.level=="3"})JobRules.fail("行政区划字典暂不可用",503)
        cached=System.currentTimeMillis() to result
        return result
    }
}
