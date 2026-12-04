package com.zz.platform.sd.hr.mail

import com.zz.platform.sd.hr.job.JobRules
import jakarta.mail.*
import org.eclipse.angus.mail.imap.IMAPFolder
import org.eclipse.angus.mail.imap.IMAPMessage
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import java.util.Properties

@Component
open class MailImapClient(private val secrets:MailSecrets) {
    fun validateHost(host:String,port:Int) {
        val allowed=Solon.cfg().get("hr.mail-capture.allowed-hosts","imap.exmail.qq.com").split(',').map{it.trim().lowercase()}.filter{it.isNotEmpty()}
        if(port!=993||host.lowercase() !in allowed||!Regex("[a-z0-9.-]+").matches(host))JobRules.fail("邮箱服务器不在服务端允许列表，请联系管理员核实",400)
    }
    open fun open(connection:Map<String,Any?>):MailImapSession {
        val host=connection["host"].toString();val port=connection["port"].toString().toInt();validateHost(host,port)
        val props=Properties().apply{
            setProperty("mail.imaps.peek","true");setProperty("mail.imaps.ssl.checkserveridentity","true")
            setProperty("mail.imaps.connectiontimeout","10000");setProperty("mail.imaps.timeout","30000");setProperty("mail.imaps.writetimeout","30000")
            setProperty("mail.imaps.partialfetch","true");setProperty("mail.imaps.fetchsize","16384");setProperty("mail.debug","false")
        }
        val store=Session.getInstance(props).getStore("imaps")
        try{store.connect(host,port,connection["email"].toString(),secrets.get(connection));val folder=store.getFolder(connection["folder"].toString()) as IMAPFolder;folder.open(Folder.READ_ONLY)
            if(folder.mode!=Folder.READ_ONLY)JobRules.fail("邮箱未以只读方式打开，已停止",503)
            return MailImapSession(store,folder)
        }catch(e:Exception){try{store.close()}catch(_:Exception){};throw e}
    }
}

class MailImapSession(private val store:Store,val folder:IMAPFolder):AutoCloseable {
    val validity get()=folder.uidValidity
    val upperUid get()=(folder.uidNext-1).coerceAtLeast(0)
    fun headers(start:Long,end:Long):List<Message> {
        if(start>end)return emptyList()
        val messages=folder.getMessagesByUID(start,end).toList()
        messages.chunked(100).forEach{chunk->folder.fetch(chunk.toTypedArray(),FetchProfile().apply{add(FetchProfile.Item.ENVELOPE);add(FetchProfile.Item.SIZE);add("Message-ID")})}
        return messages
    }
    fun message(uid:Long):Message?=folder.getMessageByUID(uid)?.also{(it as? IMAPMessage)?.setPeek(true)}
    fun folders():List<String> = store.defaultFolder.list("*").filter{it.type and Folder.HOLDS_MESSAGES!=0}.map{it.fullName}.take(200)
    override fun close(){try{if(folder.isOpen)folder.close(false)}finally{store.close()}}
}
