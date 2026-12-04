package com.zz.platform.sd.hr.recruitment

/** Upload completion establishes a record; extraction never confirms the HR review. */
object OfflineIntakeState {
    fun canIssueCode(record:Map<String,Any?>):Boolean = record["state"]=="ready" && record["claimedBy"]==null &&
        record["screeningPassed"]==true && record["applicationArchived"]!=true && record["applicationState"]!=null &&
        record["applicationState"] !in RecruitmentRules.terminal+setOf("screening_pending","screening_manual")

    fun fields(record:Map<String,Any?>,parse:Map<String,Any?> = emptyMap()):Map<String,Any?> {
        val state=record["state"].toString()
        val parsed=(parse["state"]?:record["parseState"])?.toString()
        val phase=parse["phase"]?:record["parsePhase"]
        val stage=if(state=="awaiting_review"&&parsed=="running"&&phase=="recommending")"recommending"else when(state){"awaiting_file"->"uploading";"awaiting_review"->if(record["withdrawnForReview"]==true&&parsed !in setOf("pending","running","unknown"))"needs_review"else parsed?:"uploaded";else->state}
        val labels=mapOf("uploading" to "上传未完成","uploaded" to "已收录，待解析","pending" to "解析排队中","running" to "解析中","recommending" to "推荐职位中","needs_review" to "待核对资料","blocked" to "解析待配置","failed" to "解析失败","needs_manual" to "需人工核对","unknown" to "结果待核查","cancelled" to "解析已取消","ready" to "已确认资料","claimed" to "已认领","closed" to "已关闭")
        val actions=mutableListOf("detail")
        if(state=="awaiting_review")when(parsed){
            null->actions+="parse"
            "needs_review"->actions+="review"
            "blocked","failed","needs_manual"->{actions+="retry";actions+="review"}
            "unknown"->actions+="resolve"
        }
        if(canIssueCode(record))actions+="code"
        if(OfflineReviewRules.canWithdraw(record))actions+="withdraw"
        if(OfflineReviewRules.canDeleteWithdrawn(record))actions+="delete"
        val passwordRequired=(parse["errorCode"]?:record["parseErrorCode"])=="PDF_PASSWORD_REQUIRED"
        val message=when(stage){
            "needs_review"->if(record["withdrawnForReview"]==true)"收录已撤回，请重新核对资料并确认；原投递和历史保留"else parse["message"]?.toString()?:"解析完成，请核对资料"
            "uploaded"->"文件与分组已保存，等待后台解析；可关闭页面，稍后从列表继续处理"
            "recommending"->"简历解析完成，正在调用职位推荐智能体；可在查看/核对中展开调用过程"
            "pending","running"->"后台继续解析，关闭页面不影响处理"
            "blocked"->"解析配置暂不可用，可配置后重试或人工核对资料"
            "failed"->"文件已保留，可重试解析或人工核对资料"
            "needs_manual"->if(passwordRequired)"PDF需要打开密码，请使用正确密码解锁后重新上传"else"文件暂不能自动解析，请查看原文件并人工核对"
            "unknown"->"本次解析未得到完整结果，原简历已保留。请点击“处理异常”，选择重新解析或转人工核对；仍在执行的任务暂不能重复启动"
            "ready"->if(record["applicationArchived"]==true||record["applicationState"] in RecruitmentRules.terminal)"招聘流程已结束，不能再生成或使用绑定码"else if(canIssueCode(record))"初筛复核已通过；可按需生成绑定码，也可由HR继续全线下推进，无需绑定"else "资料已确认，请从投递列表完成初筛及初筛复核；通过后可按需绑定，也可继续线下推进"
            "uploading"->"同组文件尚未传齐，不作为正式收录记录"
            else->""
        }
        val readyLabel=when {
            record["applicationArchived"]==true || record["applicationState"] in RecruitmentRules.terminal->"招聘已结束"
            record["applicationState"]=="screening_pending"->"待初筛"
            record["applicationState"]=="screening_manual"->"待初筛复核"
            record["screeningPassed"]==true->"初筛已通过"
            else->"已确认资料"
        }
        return mapOf("processingState" to stage,"processingLabel" to (if(stage=="ready")readyLabel else if(stage=="needs_manual"&&passwordRequired)"需要PDF打开密码"else labels[stage]?:stage),"processingMessage" to message,"actions" to actions)
    }
}
