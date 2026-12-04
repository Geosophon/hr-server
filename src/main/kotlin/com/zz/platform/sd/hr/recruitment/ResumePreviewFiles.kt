package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules

object ResumePreviewFiles {
    fun select(root:Long,files:List<Map<String,Any?>>,requested:Any?):Long {
        if(requested==null)return root
        val id=JobRules.positiveId(requested)
        if(id!=root&&files.none{it["assetId"].toString()==id.toString()})JobRules.fail("文件不属于本次任务简历",403)
        return id
    }
}
