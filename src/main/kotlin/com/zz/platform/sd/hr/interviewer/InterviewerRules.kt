package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import java.time.LocalDate

object InterviewerRules {
    fun selectionIds(raw:Any?,label:String):List<Long> {
        val values=raw as? List<*>?:JobRules.fail("${label}列表格式无效",400)
        if(values.size>1000)JobRules.fail("${label}数量超限",400)
        val ids=values.map{JobRules.positiveId(it,label)}
        if(ids.distinct().size!=ids.size)JobRules.fail("${label}不能重复",400)
        return ids
    }
    fun rounds(raw:Any?):List<Int> {
        if(raw==null)return emptyList()
        val values=raw as? List<*>?:JobRules.fail("面试轮次格式无效",400)
        if(values.size>100)JobRules.fail("最多设置100个面试轮次",400)
        val rounds=values.map{JobRules.integer(it,"面试轮次",1,10000)}
        if(rounds.distinct().size!=rounds.size)JobRules.fail("面试轮次不能重复",400)
        return rounds.sorted()
    }
    fun validateRounds(included:List<Int>,excluded:List<Int>) {
        if(included.any{it in excluded})JobRules.fail("同一面试轮次不能同时参加和排除",400)
    }
    fun storedRounds(raw:Any?):List<Int> = rounds(if(raw is String)com.zz.platform.sd.hr.recruitment.RecruitmentDb.json.readValue(raw,List::class.java)else raw)
    fun allowsRound(profile:Map<String,Any?>,round:Int):Boolean {
        val included=storedRounds(profile["includedRounds"]);val excluded=storedRounds(profile["excludedRounds"])
        return round !in excluded&&(included.isEmpty()||round in included)
    }

    fun minute(value:Any?,end:Boolean=false):Int {
        val text=value as? String?:JobRules.fail("时间须为HH:mm",400)
        if(end&&text=="24:00")return 1440
        if(!Regex("[0-2][0-9]:[0-5][0-9]").matches(text))JobRules.fail("时间须为HH:mm",400)
        val hour=text.take(2).toInt();if(hour>23)JobRules.fail("时间无效",400)
        val result=hour*60+text.takeLast(2).toInt();if(result%15!=0)JobRules.fail("时间需按15分钟设置",400)
        return result
    }
    private fun items(value:Any?,limit:Int):List<Map<String,Any?>> {
        val rows=value as? List<*>?:if(value==null)emptyList<Any>()else JobRules.fail("时间段格式无效",400)
        if(rows.size>limit)JobRules.fail("时间段数量超限",400)
        return rows.map{raw->val row=raw as? Map<*,*>?:JobRules.fail("时间段格式无效",400);row.entries.associate{it.key.toString() to it.value}}
    }
    fun windows(raw:Any?):List<Map<String,Any?>> {
        val result=items(raw,28).map{row->
            JobRules.rejectUnknown(row,setOf("weekday","start","end"))
            val day=JobRules.integer(row["weekday"],"星期",1,7);val start=minute(row["start"]);val end=minute(row["end"],true)
            if(end<=start)JobRules.fail("结束时间需晚于开始时间，跨夜请按两天填写",400)
            mapOf<String,Any?>("weekday" to day,"startMinute" to start,"endMinute" to end)
        }
        for((_,rows) in result.groupBy{it["weekday"]})for(pair in rows.sortedBy{it["startMinute"] as Int}.zipWithNext())if((pair.first["endMinute"] as Int)>(pair.second["startMinute"] as Int))JobRules.fail("同一天的一般时间段不能重叠",400)
        return result
    }
    fun exceptions(raw:Any?):List<Map<String,Any?>> {
        val result=items(raw,100).map{row->JobRules.rejectUnknown(row,setOf("date","start","end","available","reason"))
            val date=try{LocalDate.parse(row["date"] as? String?:"")}catch(_:Exception){JobRules.fail("例外日期无效",400)}
            val start=minute(row["start"]);val end=minute(row["end"],true);if(end<=start)JobRules.fail("例外结束时间需晚于开始时间",400)
            if(row["available"] !is Boolean)JobRules.fail("例外类型无效",400)
            mapOf<String,Any?>("dateLocal" to date,"startMinute" to start,"endMinute" to end,"available" to row["available"],"reason" to RecruitmentRules.text(row,"reason",200))}
        for((_,rows) in result.groupBy{it["dateLocal"]})for(pair in rows.sortedBy{it["startMinute"] as Int}.zipWithNext())if((pair.first["endMinute"] as Int)>(pair.second["startMinute"] as Int))JobRules.fail("同一天的例外时间段不能重叠",400)
        return result
    }
    fun clock(value:Any?):String {val minute=value.toString().toInt();return "%02d:%02d".format(minute/60,minute%60)}
}
