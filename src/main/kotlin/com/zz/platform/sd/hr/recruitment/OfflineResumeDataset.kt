package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="offline",datasetIds=["list","prepare","detail","parse","confirm","code","revoke","delete"])
@Component
class OfflineResumeDataset(private val service:OfflineResumeService,private val grouping:ResumeGroupingService,private val merging:OfflineResumeMerge,private val maintenance:OfflineResumeMaintenance,private val splitting:OfflineResumeSplit):BeanDataset() {
    private fun actor(c:Context):RecruitmentDb.Actor {if(c.zzUrl.menuId!="applicationList")JobRules.fail("线下收录入口无效",403);return RecruitmentAccess.admin(c)}
    private fun p(c:Context,id:String)=c.getParam("offline",id).orEmpty()
    fun list(c:Context):Any=service.list(p(c,"list"),actor(c))
    fun prepare(c:Context):Any {val input=p(c,"prepare");val actor=actor(c)
        return mapOf("data" to when(input["action"]){"suggestGroups"->grouping.submit(input,actor);"groupStatus"->grouping.status(input,actor);"mergePreview"->merging.preview(input,actor);"merge"->merging.merge(input,actor);"withdraw"->maintenance.withdraw(input,actor);"pageOrderPreview"->maintenance.orderPreview(input,actor);"reorderPages"->maintenance.reorder(input,actor);"splitPreview"->splitting.preview(input,actor);"split"->splitting.split(input,actor);null->service.prepare(input,actor);else->JobRules.fail("收录操作无效",400)})}
    fun detail(c:Context):Any{val input=p(c,"detail");JobRules.rejectUnknown(input,setOf("id"));return mapOf("data" to service.detail(JobRules.positiveId(input["id"]),actor(c)))}
    fun parse(c:Context):Any=mapOf("data" to service.parse(p(c,"parse"),actor(c)))
    fun confirm(c:Context):Any=mapOf("data" to service.confirm(p(c,"confirm"),actor(c)))
    fun code(c:Context):Any=mapOf("data" to service.code(p(c,"code"),actor(c)))
    fun revoke(c:Context):Any=mapOf("data" to service.revoke(p(c,"revoke"),actor(c)))
    fun delete(c:Context):Any=mapOf("data" to service.delete(p(c,"delete"),actor(c)))
}
