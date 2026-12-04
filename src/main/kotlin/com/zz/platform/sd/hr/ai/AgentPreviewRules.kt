package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.AssetService
import com.zz.platform.sd.hr.recruitment.ResumeDocuments
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

object AgentPreviewRules {
    const val MAX_BYTES=6*1024*1024
    data class Attachment(val name:String,val extension:String,val bytes:ByteArray)
    data class Media(val text:String,val pdf:LlmRules.PdfInput?,val images:List<LlmRules.ImageInput>,val files:List<Map<String,Any?>>)
    fun attachments(raw:Any?):List<Attachment> {
        val list=raw as? List<*>?:if(raw==null)emptyList<Any>()else JobRules.fail("调试附件格式无效",400)
        if(list.size>3)JobRules.fail("调试最多上传3个附件",400)
        var total=0L
        return list.map{entry->
            val map=entry as? Map<*,*>?:JobRules.fail("调试附件格式无效",400)
            JobRules.rejectUnknown(map.entries.associate{it.key.toString() to it.value},setOf("name","data"))
            val name=map["name"] as? String?:JobRules.fail("缺少附件名称",400)
            if(name.isBlank()||name.length>200||name.any{it=='/'||it=='\\'||it.isISOControl()})JobRules.fail("调试附件名称无效",400)
            val extension=name.substringAfterLast('.').lowercase()
            if(extension !in setOf("pdf","docx","txt","md","png","jpg","jpeg"))JobRules.fail("支持PDF、DOCX、UTF-8 TXT/MD及PNG/JPG；旧DOC请先转换",400)
            val encoded=map["data"] as? String?:JobRules.fail("附件内容无效",400)
            if(encoded.isEmpty()||encoded.length>MAX_BYTES*4/3+4)JobRules.fail("调试附件合计不能超过6MiB",413)
            val bytes=try{Base64.getDecoder().decode(encoded)}catch(_:IllegalArgumentException){JobRules.fail("附件编码无效",400)}
            total+=bytes.size
            if(bytes.isEmpty()||total>MAX_BYTES)JobRules.fail("调试附件合计不能超过6MiB",413)
            if(extension !in setOf("txt","md"))AssetService.validateBytes(extension,bytes)
            Attachment(name,extension,bytes)
        }
    }
    fun history(raw:Any?):List<Map<String,String>> {
        val list=raw as? List<*>?:if(raw==null)emptyList<Any>()else JobRules.fail("调试对话格式无效",400)
        if(list.size>12)JobRules.fail("调试历史最多12条，请清空后重试",400)
        return list.map{entry->val map=entry as? Map<*,*>?:JobRules.fail("调试对话格式无效",400)
            JobRules.rejectUnknown(map.entries.associate{it.key.toString() to it.value},setOf("role","content"))
            val role=map["role"]?.toString();val text=map["content"] as? String
            if(role !in setOf("user","assistant")||text.isNullOrBlank()||text.length>100000)JobRules.fail("调试历史角色或长度无效",400)
            mapOf("role" to role!!,"content" to text)}
    }
    fun media(attachments:List<Attachment>,model:Map<String,Any?>,documents:ResumeDocuments):Media {
        var pdf:LlmRules.PdfInput?=null;val images=mutableListOf<LlmRules.ImageInput>();val blocks=mutableListOf<Map<String,Any?>>()
        val files=attachments.map{file->
            val mode=when(file.extension){
                "png","jpg","jpeg"->{if(model["imageInputEnabled"]!=true)JobRules.fail("绑定模型未开启图片输入，请在大模型管理配置视觉能力或改用文字文件",400)
                    images+=LlmRules.ImageInput(file.bytes,if(file.extension=="png")"image/png"else"image/jpeg");"image"}
                "txt","md"->{val text=try{Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(file.bytes)).toString()}catch(_:Exception){JobRules.fail("文字附件须使用UTF-8编码",400)}
                    if(text.isBlank()||text.length>60000||text.contains('\u0000'))JobRules.fail("文字附件为空或超过60000字符",400)
                    blocks+=mapOf("id" to "file${blocks.size+1}","fileName" to file.name,"text" to text);"text"}
                else->{val inspected=documents.inspect(file.extension,file.bytes)
                    if(inspected["state"]!="ready")JobRules.fail("附件无法安全读取，请转换或更换文件（${inspected["reason"]}）",400)
                    if(file.extension=="pdf"&&model["pdfInputMode"]=="file"){
                        if(pdf!=null)JobRules.fail("直接PDF输入每次仅支持1份PDF",400)
                        pdf=LlmRules.PdfInput(file.bytes);"file"
                    }else{
                        if(inspected["textAvailable"]!=true)JobRules.fail("附件没有可提取文字；扫描PDF需选择支持PDF直读的模型",400)
                        for(raw in inspected["textBlocks"] as List<*>){val block=raw as Map<*,*>;blocks+=mapOf("id" to "file${blocks.size+1}","fileName" to file.name,"page" to block["page"],"text" to block["text"])}
                        "text"
                    }}
            }
            mapOf("name" to file.name,"mode" to mode,"bytes" to file.bytes.size)
        }
        if(pdf!=null&&images.isNotEmpty())JobRules.fail("直接PDF和图片请分开发送；也可把PDF配置为文字提取",400)
        return Media(if(blocks.isEmpty())""else"\n附件提取文字（textBlocks）：\n"+LlmRules.json.writeValueAsString(mapOf("textBlocks" to blocks)),pdf,images,files)
    }
}
