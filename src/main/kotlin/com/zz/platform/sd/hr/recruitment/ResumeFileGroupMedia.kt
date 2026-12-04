package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.ai.LlmRules
import com.zz.platform.sd.hr.ai.ResumeMedia

/** Build one ordered model input from all files, never silently parse only the first file. */
internal object ResumeFileGroupMedia {
    data class Prepared(val input:Map<String,Any?>,val images:List<LlmRules.ImageInput>,val reason:String?=null)
    fun prepare(files:List<Pair<Map<String,Any?>,ByteArray>>,forcePdfImages:Boolean=false,inspect:(String,ByteArray)->Map<String,Any?>):Prepared {
        val blocks=mutableListOf<Map<String,Any?>>()
        val images=mutableListOf<LlmRules.ImageInput>()
        val pages=mutableListOf<Map<String,Any?>>()
        var textSize=0;var imageBytes=0L
        fun failure(reason:String)=Prepared(emptyMap(),emptyList(),reason)
        for((asset,bytes) in files){
            val name=asset["fileName"].toString();val extension=name.substringAfterLast('.').lowercase()
            if(extension in setOf("png","jpg","jpeg")){
                images+=LlmRules.ImageInput(bytes,asset["mimeType"].toString());imageBytes+=bytes.size
                pages+=mapOf("page" to pages.size+1,"fileName" to name,"imageIndex" to images.size)
            }else{
                val renderPdf=extension=="pdf"&&forcePdfImages
                val doc=inspect(if(renderPdf)"pdf-images"else extension,bytes)
                if(doc["state"]!="ready")return failure(doc["reason"].toString())
                if(!renderPdf&&doc["textAvailable"]==true&&doc["requiresImages"]!=true){
                    val page=pages.size+1
                    pages+=mapOf("page" to page,"fileName" to name)
                    for(raw in doc["textBlocks"] as? List<*> ?: emptyList<Any?>()){
                        val block=RecruitmentDb.jsonMap(raw);val text=block["text"].toString();textSize+=text.length
                        if(textSize>60000)return failure("TEXT_LIMIT")
                        blocks+=mapOf("id" to "p${blocks.size+1}","page" to page,"fileName" to name,"text" to text)
                    }
                }else if(extension=="pdf"){
                    val rendered=if(renderPdf)doc else inspect("pdf-images",bytes)
                    if(rendered["state"]!="ready")return failure(rendered["reason"].toString())
                    for(raw in rendered["images"] as? List<*> ?: emptyList<Any?>()){
                        val image=RecruitmentDb.jsonMap(raw);val data=java.util.Base64.getDecoder().decode(image["data"].toString())
                        images+=LlmRules.ImageInput(data,image["mimeType"].toString());imageBytes+=data.size
                        pages+=mapOf("page" to pages.size+1,"fileName" to name,"imageIndex" to images.size)
                    }
                }else return failure("NO_EXTRACTABLE_TEXT")
            }
            if(pages.size>30||images.size>30)return failure("PAGE_LIMIT")
            if(imageBytes>ResumeFileLimits.MAX_BYTES)return failure("IMAGE_SIZE_LIMIT")
        }
        return Prepared(ResumeMedia.input("file_group",pages.size)+mapOf("pages" to pages,"textBlocks" to blocks),images)
    }
}
