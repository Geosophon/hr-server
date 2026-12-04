package com.zz.platform.sd.hr.mail

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.Component

@Component
class MailConnectionService(private val secrets:MailSecrets,private val imap:MailImapClient) {
    fun list()=RecruitmentDb.query("select ${MailDb.CONNECTION} from hr_mail_connection where tenant_id=? and application_id=? order by id desc limit 100",RecruitmentDb.scope).map(MailDb::publicConnection)
    fun detail(id:Long)=MailDb.publicConnection(MailDb.connection(id))
    fun owners()=RecruitmentDb.query(getSysDb(),"select distinct u.id as value,u.name as label from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and m.tenant_id=? and m.application_id=? order by label limit 500",RecruitmentDb.scope).filter{HrAccess.hasButton(RecruitmentDb.Actor(JobRules.positiveId(it["value"]),it["label"].toString(),"employee"),"mailCaptureList","search")}
    fun save(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","name","email","host","port","folder","ownerId","captureMode","sinceAt","intervalSeconds","rulesConfig","secret"))
        val id=input["id"]?.let{JobRules.positiveId(it)}?:RecruitmentDb.id()
        val email=RecruitmentRules.text(input,"email",254,true).lowercase();if(!Regex("[^\\s@]+@[^\\s@]+\\.[^\\s@]+").matches(email))JobRules.fail("邮箱地址格式无效",400)
        val host=RecruitmentRules.text(input,"host",254,true).lowercase();val port=JobRules.integer(input["port"]?:993,"端口",993,993);imap.validateHost(host,port)
        val folder=RecruitmentRules.text(input,"folder",255,true);val owner=JobRules.positiveId(input["ownerId"])
        MailAccess.owner(mapOf("ownerId" to owner))
        val mode=RecruitmentRules.text(input,"captureMode",16,true);if(mode !in setOf("new_only","since"))JobRules.fail("首次采集范围无效",400)
        val since=if(mode=="since")RecruitmentDb.instant(input["sinceAt"])else null
        val rules=MailTitleRules.config(input["rulesConfig"])
        return RecruitmentDb.tx{db->
            val old=if(input["id"]!=null)MailDb.connection(id,db,true).also{RecruitmentRules.checkRevision(it,input,"邮箱配置")}else null
            if(old?.get("enabled")==true||old?.get("leaseToken")!=null&&old["leaseUntil"]!=null&&RecruitmentDb.instant(old["leaseUntil"])>RecruitmentDb.now())JobRules.fail("请先停用连接并等待当前采集结束后修改",409)
            val changed=old!=null&&(old["email"]!=email||old["host"]!=host||old["folder"]!=folder||old["captureMode"]!=mode||old["sinceAt"]?.toString()!=since?.toString()?.plus("Z"))
            val secret=input["secret"]?.toString().orEmpty()
            val accountChanged=old!=null&&(old["email"]!=email||old["host"]!=host)
            val ref=if(secret.isNotBlank())secrets.store(db,id,secret,actor)else if(accountChanged)null else old?.get("credentialRef")
            val values=mapOf("leaseToken" to null,"leaseUntil" to null,"name" to RecruitmentRules.text(input,"name",120,true),"email" to email,"host" to host,"port" to port,"folder" to folder,"ownerId" to owner,"captureMode" to mode,"sinceAt" to since,"intervalSeconds" to JobRules.integer(input["intervalSeconds"]?:300,"同步周期",60,3600),"rulesConfig" to RecruitmentDb.encode(rules),"rulesRevision" to ((old?.get("rulesRevision")?.toString()?.toInt()?:0)+1),"credentialRef" to ref,"testedRevision" to null,"health" to "untested","errorCode" to null,"revision" to ((old?.get("revision")?.toString()?.toInt()?:0)+1))+
                (if(changed)mapOf("scopeVersion" to old!!["scopeVersion"].toString().toInt()+1,"initialized" to false,"scanUid" to 0L,"uidValidity" to null,"historyUpperUid" to null)else emptyMap())
            if(old==null)RecruitmentDb.insert(db,"hr_mail_connection",values,actor,id)else RecruitmentDb.update(db,"hr_mail_connection",id,values,actor)
            if(changed)RecruitmentDb.updateWhere(db,"hr_mail_message",mapOf("state" to "resync_required","errorCode" to "SCOPE_CHANGED","reason" to "邮箱采集范围已变化，请人工处理此历史记录"),"connection_id=? and scope_version<>? and state in ('pending','running','retry_wait','blocked','failed','unknown')",listOf(id,MailDb.connection(id,db)["scopeVersion"]),actor)
            MailDb.event(db,id,null,"configuration_saved","邮箱配置已保存，连接保持停用",actor,mapOf("previous" to old?.filterKeys{it in setOf("email","host","folder","ownerId","scopeVersion")},"current" to mapOf("email" to email,"host" to host,"folder" to folder,"ownerId" to owner,"scopeVersion" to MailDb.connection(id,db)["scopeVersion"])))
            MailDb.publicConnection(MailDb.connection(id,db))
        }
    }
    fun test(input:Map<String,Any?>,actor:RecruitmentDb.Actor,folders:Boolean=false):Any {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"));val id=JobRules.positiveId(input["id"]);val row=MailDb.connection(id);RecruitmentRules.checkRevision(row,input,"邮箱配置")
        if(row["enabled"]==true)JobRules.fail("请先停用连接再执行连接测试",409)
        val names=try{imap.open(row).use{it.folders()}}catch(e:Exception){FailureLog.warn("mail.connection.test.failed",e,"connectionId" to id);JobRules.fail("邮箱只读连接失败，请核对服务器、客户端授权凭据及协议权限",503)}
        RecruitmentDb.tx{db->val current=MailDb.connection(id,db,true);RecruitmentRules.checkRevision(current,input,"邮箱配置");RecruitmentDb.update(db,"hr_mail_connection",id,mapOf("testedRevision" to current["revision"],"health" to "tested","errorCode" to null),actor);MailDb.event(db,id,null,"connection_tested","只读连接及文件夹访问已验证，未采集内容",actor)}
        return if(folders)names else detail(id)
    }
    fun action(action:String,input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","confirmed"))
        val id=JobRules.positiveId(input["id"])
        // Capture the UID boundary before enabling, not at a later worker tick: mail arriving
        // between the click and the first poll must remain eligible for collection.
        val baseline=if(action=="enable"){
            val configured=MailDb.connection(id);RecruitmentRules.checkRevision(configured,input,"邮箱配置")
            if(configured["testedRevision"].toString()!=configured["revision"].toString())JobRules.fail("请先测试当前修订的邮箱连接",409)
            MailAccess.owner(configured)
            if(configured["initialized"]!=true)try{imap.open(configured).use{it.validity to it.upperUid}}catch(e:Exception){FailureLog.warn("mail.connection.enable.failed",e,"connectionId" to id);JobRules.fail("启用前无法建立只读采集起点，请检查邮箱连接",503)}else null
        }else null
        RecruitmentDb.tx{db->val row=MailDb.connection(id,db,true);RecruitmentRules.checkRevision(row,input,"邮箱配置")
            val changes:Map<String,Any?> = when(action){
                "enable"->{if(row["testedRevision"].toString()!=row["revision"].toString())JobRules.fail("请先测试当前修订的邮箱连接",409);MailAccess.owner(row);mapOf("enabled" to true,"health" to "ready","nextSyncAt" to RecruitmentDb.now())+(baseline?.let{mapOf("initialized" to true,"uidValidity" to it.first,"historyUpperUid" to it.second,"scanUid" to if(row["captureMode"]=="new_only")it.second else 0L)}?:emptyMap())}
                "disable"->mapOf("enabled" to false,"health" to "disabled")
                "sync"->{if(row["enabled"]!=true)JobRules.fail("请先启用邮箱连接",409);mapOf("nextSyncAt" to RecruitmentDb.now())}
                "resync"->{if(row["enabled"]==true||input["confirmed"]!=true)JobRules.fail("请先停用并明确确认重新建立采集起点",409);mapOf("initialized" to false,"uidValidity" to null,"historyUpperUid" to null,"scanUid" to 0L,"scopeVersion" to row["scopeVersion"].toString().toInt()+1,"health" to "untested","testedRevision" to null)}
                else->JobRules.fail("邮箱操作无效",400)
            }
            RecruitmentDb.update(db,"hr_mail_connection",id,changes+mapOf("revision" to row["revision"].toString().toInt()+1)+(if(action=="enable")mapOf("testedRevision" to row["revision"].toString().toInt()+1)else emptyMap()),actor);MailDb.event(db,id,null,action,"邮箱连接操作已登记",actor)
        };return detail(id)
    }
}
