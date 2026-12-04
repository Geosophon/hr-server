package com.zz.platform.sd.hr.recruitment
import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component
@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="interviewProvider",datasetIds=["events"])
@Component
class InterviewProviderDataset(private val service:InterviewService,private val worker:RecruitmentWorker):BeanDataset(){
 fun events(c:Context):Any{
  if(c.zzUrl.toPath().trim('/')!=com.zz.platform.sd.hr.security.ProviderEventsAuth.PATH || org.noear.solon.core.handle.Context.current().attr<Boolean>("hr.provider.verified")!=true)JobRules.fail("回调未获验证",403)
  JobRules.rejectUnknown(c.param,setOf("interviewProvider.events"));val result=service.providerEvents(c.getParam("interviewProvider","events").orEmpty());(result as? Map<*,*>)?.get("executionId")?.let{worker.wakeAi(JobRules.positiveId(it))};return mapOf("data" to result)
 }
}
