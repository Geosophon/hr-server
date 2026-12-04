package com.zz.platform.sd.hr.recruitment
import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.Component
@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="candidateRtc",datasetIds=["prepare","status","wait","joinToken","leave","captureTasks","prepareCapture"])
@Component
class CandidateRtcDataset(private val service:RtcMeetingService):BeanDataset(){
 private fun p(c:Context,id:String):Map<String,Any?> {if(c.zzUrl.menuId!="candidateRtc")JobRules.fail("候选视频入口无效",403);JobRules.rejectUnknown(c.param,setOf("candidateRtc.$id"));return c.getParam("candidateRtc",id).orEmpty()}
 fun prepare(c:Context):Any=mapOf("data" to service.prepare(p(c,"prepare"),RecruitmentAccess.candidate(c)))
 fun status(c:Context):Any=mapOf("data" to service.prepare(p(c,"status"),RecruitmentAccess.candidate(c)))
 fun wait(c:Context):Any=mapOf("data" to service.wait(p(c,"wait"),RecruitmentAccess.candidate(c)))
 fun joinToken(c:Context):Any=mapOf("data" to service.join(p(c,"joinToken"),RecruitmentAccess.candidate(c)))
 fun leave(c:Context):Any=mapOf("data" to service.leave(p(c,"leave"),RecruitmentAccess.candidate(c)))
 fun captureTasks(c:Context):Any=mapOf("data" to service.captureTasks(p(c,"captureTasks"),RecruitmentAccess.candidate(c)))
 fun prepareCapture(c:Context):Any=mapOf("data" to service.prepareCapture(p(c,"prepareCapture"),RecruitmentAccess.candidate(c)))
}
