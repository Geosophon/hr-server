package com.zz.platform.sd.hr.recruitment
import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.Component
@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="rtcMeeting",datasetIds=["saveNotes","create","switchProvider","prepare","status","joinToken","leave","search","transcripts","reviseTranscript","photos","photoTicket","admit","remove","end"])
@Component
class RtcMeetingDataset(private val service:RtcMeetingService):BeanDataset(){
 fun saveNotes(c:Context):Any=mapOf("data" to service.saveNotes(p(c,"saveNotes"),actor(c)))
 private fun actor(c:Context):RecruitmentDb.Actor {if(c.zzUrl.menuId !in setOf("meetingList","appointmentList","interviewTaskList"))JobRules.fail("视频面试入口无效",403);return HrAccess.actor(c)}
 private fun p(c:Context,id:String):Map<String,Any?> {JobRules.rejectUnknown(c.param,setOf("rtcMeeting.$id"));return c.getParam("rtcMeeting",id).orEmpty()}
 fun create(c:Context):Any=mapOf("data" to service.create(p(c,"create"),actor(c)))
 fun switchProvider(c:Context):Any=mapOf("data" to service.switchExternal(p(c,"switchProvider"),actor(c)))
 fun prepare(c:Context):Any=mapOf("data" to service.prepare(p(c,"prepare"),actor(c)))
 fun status(c:Context):Any=mapOf("data" to service.prepare(p(c,"status"),actor(c)))
 fun joinToken(c:Context):Any=mapOf("data" to service.join(p(c,"joinToken"),actor(c)))
 fun leave(c:Context):Any=mapOf("data" to service.leave(p(c,"leave"),actor(c)))
 fun search(c:Context):Any=mapOf("data" to service.search(p(c,"search"),actor(c)))
 fun transcripts(c:Context):Any=mapOf("data" to service.transcripts(p(c,"transcripts"),actor(c)))
 fun reviseTranscript(c:Context):Any=mapOf("data" to service.revise(p(c,"reviseTranscript"),actor(c)))
 fun photos(c:Context):Any=mapOf("data" to service.photos(p(c,"photos"),actor(c)))
 fun photoTicket(c:Context):Any=mapOf("data" to service.photoTicket(p(c,"photoTicket"),actor(c)))
 fun admit(c:Context):Any=mapOf("data" to service.control("admit",p(c,"admit"),actor(c)))
 fun remove(c:Context):Any=mapOf("data" to service.control("remove",p(c,"remove"),actor(c)))
 fun end(c:Context):Any=mapOf("data" to service.control("end",p(c,"end"),actor(c)))
}
