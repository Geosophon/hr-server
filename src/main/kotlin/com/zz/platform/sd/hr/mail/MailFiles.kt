package com.zz.platform.sd.hr.mail

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.AssetService
import com.zz.platform.sd.hr.recruitment.ResumeFileLimits
import com.zz.platform.sd.hr.recruitment.ResumeChecksums
import jakarta.mail.*
import org.jsoup.Jsoup
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

object MailFileStore {
    private val base get()=Path.of(".local/private-mail-capture").toAbsolutePath().normalize()
    fun put(bytes:ByteArray):String {
        if(Files.isSymbolicLink(base))JobRules.fail("采集存储目录不可用",503)
        Files.createDirectories(base);Files.setPosixFilePermissions(base,PosixFilePermissions.fromString("rwx------"))
        val key=UUID.randomUUID().toString();val temp=Files.createTempFile(base,"download-",".tmp",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        try{Files.write(temp,bytes);Files.move(temp,base.resolve(key),java.nio.file.StandardCopyOption.ATOMIC_MOVE)}finally{Files.deleteIfExists(temp)}
        return key
    }
    fun path(key:String):Path {
        if(!Regex("[a-f0-9-]{36}").matches(key))JobRules.fail("采集文件不可用",404)
        val path=base.resolve(key)
        if(Files.isSymbolicLink(base)||Files.isSymbolicLink(path)||!Files.isRegularFile(path))JobRules.fail("采集文件不可用",404)
        return path
    }
    fun read(key:String,limit:Int=ResumeFileLimits.MAX_BYTES)=Files.newInputStream(path(key)).use{bounded(it,limit)}
    fun bounded(input:InputStream,limit:Int):ByteArray {val bytes=input.readNBytes(limit+1);if(bytes.size>limit)JobRules.fail("邮件内容超过读取上限",413);return bytes}
    fun remove(key:String){Files.deleteIfExists(path(key))}
}

object MailMime {
    data class Body(val text:String,val truncated:Boolean)
    data class Attachment(val path:String,val name:String,val part:Part,val needsReview:Boolean)
    private val formats=setOf("pdf","docx","doc","png","jpg","jpeg")
    /** With IMAPMessage this walks server BODYSTRUCTURE, not attachment streams. */
    fun leaves(root:Part):List<Pair<String,Part>> {
        val out=mutableListOf<Pair<String,Part>>();var count=0
        fun visit(part:Part,path:String,depth:Int){
            if(++count>200||depth>10)JobRules.fail("邮件结构超过处理上限",413)
            if(part.isMimeType("multipart/*")){val multi=part.content as? Multipart?:JobRules.fail("邮件结构无效",400);for(i in 0 until multi.count)visit(multi.getBodyPart(i),if(path.isEmpty())"${i+1}"else"$path.${i+1}",depth+1)}
            else out+=path.ifEmpty{"1"} to part
        }
        visit(root,"",0);return out
    }
    fun body(root:Part):Body {
        val parts=leaves(root).map{it.second}.filter{it.fileName.isNullOrBlank()&&!it.disposition.equals(Part.ATTACHMENT,true)}
        val plain=parts.filter{it.isMimeType("text/plain")};val selected=plain.ifEmpty{parts.filter{it.isMimeType("text/html")}}
        val text=StringBuilder();var total=0;var truncated=false
        for(part in selected){
            val remaining=1024*1024-total;if(remaining<=0){truncated=true;break}
            val raw=part.inputStream.use{it.readNBytes(remaining+1)};total+=raw.size
            if(raw.size>remaining)truncated=true
            val charset=try{jakarta.mail.internet.ContentType(part.contentType).getParameter("charset")?.let{java.nio.charset.Charset.forName(it)}?:Charsets.UTF_8}catch(_:Exception){truncated=true;Charsets.UTF_8}
            val value=raw.take(remaining).toByteArray().toString(charset)
            if('\uFFFD' in value)truncated=true // A lossy decode cannot support an automatic negative decision.
            val clean=if(part.isMimeType("text/html"))Jsoup.parse(value).apply{select("script,style,noscript,head,[hidden],[aria-hidden=true]").remove()}.wholeText()else value
            text.append(clean).append('\n');if(text.length>20000){truncated=true;break}
        }
        return Body(text.toString().take(20000),truncated)
    }
    fun attachments(root:Part):List<Attachment> = leaves(root).mapNotNull{(path,part)->
        val raw=part.fileName?:when {
            part.isMimeType("application/pdf")->"简历附件-$path.pdf"
            part.isMimeType("application/msword")->"简历附件-$path.doc"
            part.isMimeType("application/vnd.openxmlformats-officedocument.wordprocessingml.document")->"简历附件-$path.docx"
            else->return@mapNotNull null
        }
        val safe=raw.replace('\\','/').substringAfterLast('/').replace(Regex("[\\p{Cntrl}]"),"")
        val ext=safe.substringAfterLast('.',"").lowercase()
        if(ext !in formats)return@mapNotNull null
        val name=if(safe.length<=180)safe else safe.substringBeforeLast('.').take(170)+".$ext"
        val inline=part.disposition.equals(Part.INLINE,true)
        if(ext in setOf("png","jpg","jpeg")&&inline&&part.size in 1..32768&&!part.getHeader("Content-ID").isNullOrEmpty()&&Regex("^(logo|signature|icon)[._-]",RegexOption.IGNORE_CASE).containsMatchIn(name))return@mapNotNull null
        Attachment(path,name,part,inline)
    }.also{if(it.size>30)JobRules.fail("候选附件超过30个，需人工处理",413)}
    fun bytes(file:Attachment):Pair<ByteArray,String> {
        val bytes=file.part.inputStream.use{MailFileStore.bounded(it,ResumeFileLimits.MAX_BYTES)}
        if(bytes.isEmpty())JobRules.fail("附件为空",400)
        val mime=AssetService.validateBytes(file.name.substringAfterLast('.').lowercase(),bytes)
        return bytes to mime
    }
    fun hash(bytes:ByteArray)=ResumeChecksums.sha256(bytes)
}
