package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="evaluationCopy",datasetIds=["recipients","sent","append","detail","download"])
@Component
class EvaluationCopyDataset(private val assets:AssetService):BeanDataset(){
    fun recipients(c:Context):Any{JobRules.rejectUnknown(c.getParam("evaluationCopy","recipients").orEmpty(),emptySet());return mapOf("data" to EvaluationCopies.recipients(HrAccess.actor(c)))}
    fun sent(c:Context):Any=mapOf("data" to EvaluationCopies.sent(c.getParam("evaluationCopy","sent").orEmpty(),HrAccess.actor(c)))
    fun append(c:Context):Any=mapOf("data" to EvaluationCopies.append(c.getParam("evaluationCopy","append").orEmpty(),HrAccess.actor(c)))
    fun detail(c:Context):Any=mapOf("data" to EvaluationCopies.detail(c.getParam("evaluationCopy","detail").orEmpty(),HrAccess.actor(c),assets))
    fun download(c:Context):Any=mapOf("data" to EvaluationCopies.download(c.getParam("evaluationCopy","download").orEmpty(),HrAccess.actor(c),assets))
}
