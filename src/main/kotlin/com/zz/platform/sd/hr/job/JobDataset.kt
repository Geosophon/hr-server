package com.zz.platform.sd.hr.job

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import org.noear.solon.annotation.Component
import com.zz.platform.sd.hr.settings.CategoryService

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="job",datasetIds=["detail","save","publish","close","delete","history","departments","categories","regions","publicList","publicDetail"])
@Component
class JobDataset(private val repository: JobRepository,private val categoryService:CategoryService,private val regionService:JobRegionService) : BeanDataset() {
    fun regions(context:Context):Any {
        JobAccess.admin(context);JobRules.rejectUnknown(input(context,"regions"),emptySet())
        return mapOf("data" to regionService.regions())
    }
    private fun input(context: Context, id: String): Map<String, Any?> = context.getParam("job",id).orEmpty()
    private fun action(context: Context, id: String): Triple<Long,Int,JobAccess.Actor> {
        val actor=JobAccess.admin(context);val data=input(context,id)
        JobRules.rejectUnknown(data,setOf("id","expectedRevision"))
        val id=JobRules.positiveId(data["id"]);com.zz.platform.sd.hr.security.HrAccess.requireEmployee(com.zz.platform.sd.hr.recruitment.RecruitmentDb.Actor(actor.id,actor.name,"employee"))
        return Triple(id,JobRules.revision(data),actor)
    }
    fun detail(context: Context): Any {
        val actor=JobAccess.admin(context);val data=input(context,"detail");JobRules.rejectUnknown(data,setOf("id"));com.zz.platform.sd.hr.security.HrAccess.requireEmployee(com.zz.platform.sd.hr.recruitment.RecruitmentDb.Actor(actor.id,actor.name,"employee"))
        return mapOf("data" to repository.detail(JobRules.positiveId(data["id"])))
    }
    fun save(context: Context): Any = mapOf("data" to repository.save(input(context,"save"),JobAccess.admin(context)))
    fun publish(context: Context): Any { val(id,revision,actor)=action(context,"publish");return mapOf("data" to repository.publish(id,revision,actor)) }
    fun close(context: Context): Any { val(id,revision,actor)=action(context,"close");return mapOf("data" to repository.close(id,revision,actor)) }
    fun delete(context:Context):Any {val(id,revision,actor)=action(context,"delete");return mapOf("data" to repository.delete(id,revision,actor))}
    fun history(context: Context): Any {
        val actor=JobAccess.admin(context);val data=input(context,"history");JobRules.rejectUnknown(data,setOf("id"));com.zz.platform.sd.hr.security.HrAccess.requireEmployee(com.zz.platform.sd.hr.recruitment.RecruitmentDb.Actor(actor.id,actor.name,"employee"))
        return mapOf("data" to repository.history(JobRules.positiveId(data["id"])))
    }
    fun departments(context: Context): Any {
        JobAccess.admin(context)
        return mapOf("data" to repository.departments().map { mapOf("label" to it["name"],"value" to it["id"].toString()) })
    }
    fun categories(context:Context):Any {
        JobAccess.admin(context)
        val all=categoryService.options();val parents=all.mapNotNull{it["parentId"]}.toSet()
        return mapOf("data" to all.filter{it["value"] !in parents})
    }
    private fun publicInput(context: Context, id: String): Map<String, Any?> {
        JobAccess.public(context)
        JobRules.rejectUnknown(context.param,setOf("job.$id"))
        return input(context,id)
    }
    fun publicList(context: Context): Any = repository.publicList(publicInput(context,"publicList"))
    fun publicDetail(context: Context): Any = mapOf("data" to repository.publicDetail(publicInput(context,"publicDetail")))
}
