package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import java.io.ByteArrayOutputStream

internal object OfflineSplitRules {
    fun groups(raw:Any?,keys:List<String>):List<List<String>> {
        val groups=(raw as? List<*>)?.map{group->(group as? List<*>)?.map{it?.toString().orEmpty()}?:JobRules.fail("拆分分组无效",400)}?:JobRules.fail("请分配拆分后的简历",400)
        if(groups.size !in 2..30||groups.any{it.isEmpty()})JobRules.fail("至少拆成两份简历，每份至少保留一页",400)
        val assigned=groups.flatten()
        if(assigned.size!=keys.size||assigned.distinct().size!=assigned.size||assigned.toSet()!=keys.toSet())JobRules.fail("请将全部页面各分配一次，不能遗漏、重复或加入其他简历",409)
        return groups
    }
    private fun <T> pdf(bytes:ByteArray,block:(PDDocument)->T):T {
        if(bytes.size !in 1..ResumeFileLimits.MAX_BYTES)JobRules.fail("PDF大小超限",400)
        try{return Loader.loadPDF(bytes).use{doc->
            if(doc.isEncrypted||!doc.currentAccessPermission.canExtractContent()||!doc.currentAccessPermission.canAssembleDocument())JobRules.fail("PDF有密码或限制拆分，请先提供可编辑的PDF",409)
            if(doc.numberOfPages !in 2..30)JobRules.fail("仅支持拆分2至30页的PDF",409)
            block(doc)
        }}catch(e:com.zz.platform.sd.core.exception.ZZException){throw e}catch(_:Exception){JobRules.fail("PDF无法读取或拆分，请检查原文件",409)}
    }
    fun pdfPageCount(bytes:ByteArray)=pdf(bytes){it.numberOfPages}
    fun pdfGroups(bytes:ByteArray,groups:List<List<String>>):List<ByteArray> = pdf(bytes){source->
        val checked=groups(groups,(1..source.numberOfPages).map{it.toString()})
        checked.map{pages->PDDocument().use{target->
            // Stable identifiers keep repeated exports byte-identical for content deduplication.
            target.documentId=0L
            pages.forEach{key->val page=source.getPage(key.toInt()-1);target.importPage(page).resources=page.resources}
            ByteArrayOutputStream().use{out->target.save(out);out.toByteArray().also{if(it.size>ResumeFileLimits.MAX_BYTES)JobRules.fail("拆分后的PDF超过20MB",413)}}
        }}
    }
}
