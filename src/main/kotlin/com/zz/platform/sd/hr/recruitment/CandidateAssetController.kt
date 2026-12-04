package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.model.R
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.*
import org.noear.solon.core.handle.Context
import org.noear.solon.core.handle.UploadedFile

/** Only file bytes use a controller: business tickets/ownership still go through Dataset. */
@Controller
@Mapping("/candidate-assets")
class CandidateAssetController(private val documents:com.zz.platform.sd.hr.offer.OfferDocumentJobs,private val assets:AssetService,private val parsing:ResumeParsingService,private val submissions:ResumeUploadSubmission){
    @Post @Mapping("/upload")
    fun upload(file:UploadedFile?):Any=try{
        val result=assets.upload(Context.current().header("X-HR-Asset-Ticket").orEmpty(),file){db,assetId,actor->
            val id=parsing.enqueueTask(db,mapOf("assetId" to assetId),actor)
            submissions.prepare(db,assetId,id,actor);id
        }
        result["parseId"]?.let{parsing.start(JobRules.positiveId(it))}
        if(result["offlineReady"]==true)result["resumeAssetId"]?.let{parsing.startOffline(JobRules.positiveId(it))}
        R.success(result)
    }catch(e:ZZException){FailureLog.request("asset.request.failed",e);R.fail(e.code,e.message)}catch(e:Exception){FailureLog.error("asset.request.failed",e);R.fail(500,"文件上传失败，请重新选择")}
    @Get @Mapping("/offer-document")
    fun offerDocument():Any=try{Context.current().headerSet("Cache-Control","private, no-store");Context.current().headerSet("X-Content-Type-Options","nosniff");documents.content(Context.current().header("X-HR-Asset-Ticket").orEmpty())}catch(e:ZZException){FailureLog.request("asset.request.failed",e);R.fail(e.code,e.message)}catch(e:Exception){FailureLog.error("asset.request.failed",e);R.fail(500,"文书读取失败，请重试")}
    @Get @Mapping("/content")
    fun content():Any=try{Context.current().headerSet("Cache-Control","private, no-store");Context.current().headerSet("X-Content-Type-Options","nosniff");assets.content(Context.current().header("X-HR-Asset-Ticket").orEmpty())}catch(e:ZZException){FailureLog.request("asset.request.failed",e);R.fail(e.code,e.message)}catch(e:Exception){FailureLog.error("asset.request.failed",e);R.fail(500,"文件读取失败，请重试")}
}
