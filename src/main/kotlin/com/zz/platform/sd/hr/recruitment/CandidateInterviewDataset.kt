package com.zz.platform.sd.hr.recruitment
import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component
@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="candidateInterview",datasetIds=["prepare","start","heartbeat","transcript","finish","recover"])
@Component
class CandidateInterviewDataset(private val service:InterviewService):BeanDataset(){
 private fun p(c:Context,id:String):Map<String,Any?>{RecruitmentAccess.candidate(c);if(c.zzUrl.menuId!="candidateInterview")JobRules.fail("面试入口无效",403);JobRules.rejectUnknown(c.param,setOf("candidateInterview.$id"));return c.getParam("candidateInterview",id).orEmpty()}
 fun prepare(c:Context):Any=mapOf("data" to service.prepare(p(c,"prepare"),RecruitmentAccess.candidate(c)))
 fun start(c:Context):Any=mapOf("data" to service.start(p(c,"start"),RecruitmentAccess.candidate(c)))
 fun heartbeat(c:Context):Any=mapOf("data" to service.heartbeat(p(c,"heartbeat"),RecruitmentAccess.candidate(c)))
 fun transcript(c:Context):Any=mapOf("data" to service.transcript(p(c,"transcript"),RecruitmentAccess.candidate(c)))
 fun finish(c:Context):Any=mapOf("data" to service.finish(p(c,"finish"),RecruitmentAccess.candidate(c)))
 fun recover(c:Context):Any=mapOf("data" to service.recover(p(c,"recover"),RecruitmentAccess.candidate(c)))
}
