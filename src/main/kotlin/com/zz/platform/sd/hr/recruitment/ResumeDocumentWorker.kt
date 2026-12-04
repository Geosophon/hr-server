package com.zz.platform.sd.hr.recruitment

import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import java.io.ByteArrayOutputStream
import java.io.Writer
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream
import java.util.Base64
import javax.imageio.ImageIO
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants

/** Separate process entry point: no Solon application, database, network or hiring operations. */
object ResumeDocumentWorker {
    private class Limit:RuntimeException()
    private class BoundedText(private val remaining:Int):Writer(){val text=StringBuilder()
        override fun write(chars:CharArray,offset:Int,length:Int){if(text.length+length>remaining)throw Limit();text.append(chars,offset,length)}
        override fun flush(){};override fun close(){}
    }
    fun read(extension:String,bytes:ByteArray):Map<String,Any?> {
        if(bytes.size !in 1..ResumeFileLimits.MAX_BYTES)return manual("FILE_SIZE_LIMIT")
        return try {when(extension){
            "pdf","pdf-images"->Loader.loadPDF(bytes).use{doc->
                if(doc.numberOfPages !in 1..30)return manual("PAGE_LIMIT")
                // Loading has already verified any opening password. Copy restrictions do not prevent rendering.
                if(extension=="pdf-images")return renderPages(doc)
                fun images(reason:String)=mapOf<String,Any?>("state" to "ready","pageCount" to doc.numberOfPages,"textBlocks" to emptyList<Any>(),"textAvailable" to false,"requiresImages" to true,"imageReason" to reason)
                if(doc.isEncrypted||!doc.currentAccessPermission.canExtractContent())return images("PDF_ACCESS_RESTRICTED")
                try {
                    val graphics=(0 until doc.numberOfPages).map{ResumePdfGraphics(doc.getPage(it))}
                    if(graphics.any{it.coversBody()})return images("PDF_RASTER_CONTENT")
                    var total=0;val blocks=(1..doc.numberOfPages).mapNotNull{page->
                        val writer=BoundedText(60000-total);PDFTextStripper().apply{startPage=page;endPage=page;sortByPosition=true}.writeText(doc,writer)
                        val text=writer.text.toString().trim();total+=text.length
                        if(text.isBlank())null else mapOf("id" to "p$page","page" to page,"text" to text)}
                    if(graphics.withIndex().any{(index,page)->page.hasUnextractedGraphics(blocks.firstOrNull{it["page"]==index+1}?.get("text")?.toString()?.length?:0)})return images("PDF_OUTLINED_CONTENT")
                    mapOf("state" to "ready","pageCount" to doc.numberOfPages,"textBlocks" to blocks,"textAvailable" to blocks.isNotEmpty())
                }catch(limit:Limit){throw limit}catch(_:Exception){images("PDF_TEXT_EXTRACTION_FAILED")}}

            "docx"->word(bytes)
            "doc"->manual("LEGACY_WORD_CONVERTER_REQUIRED")
            else->manual("UNSUPPORTED_FORMAT")
        }}catch(_:InvalidPasswordException){manual("PDF_PASSWORD_REQUIRED")}catch(_:Limit){manual("TEXT_LIMIT")}catch(_:Exception){manual("DOCUMENT_UNREADABLE")}
    }
    /** Runs in the same bounded child process as text inspection, never in a database transaction. */
    private fun renderPages(doc:org.apache.pdfbox.pdmodel.PDDocument):Map<String,Any?> {
        // Keep image encoding inside the bounded heap, without global temporary image-cache files.
        ImageIO.setUseCache(false)
        val renderer=PDFRenderer(doc).apply{isSubsamplingAllowed=true}
        var total=0L
        val pages=(0 until doc.numberOfPages).map{index->
            val page=doc.getPage(index);val box=page.cropBox;val width=box.width.toDouble();val height=box.height.toDouble()
            if(!width.isFinite()||!height.isFinite()||width<=0||height<=0)return manual("PDF_PAGE_SIZE_INVALID")
            val scale=minOf(2.0,2048.0/maxOf(width,height),kotlin.math.sqrt(3000000.0/(width*height))).toFloat()
            if(!scale.isFinite()||scale<=0)return manual("PDF_PAGE_SIZE_INVALID")
            val image=renderer.renderImage(index,scale,ImageType.RGB)
            val data=try{ByteArrayOutputStream().use{out->if(!ImageIO.write(image,"jpeg",out))return manual("PDF_IMAGE_ENCODING_FAILED");out.toByteArray()}}finally{image.flush()}
            total+=data.size
            if(data.size>2*1024*1024||total>ResumeFileLimits.MAX_BYTES)return manual("PDF_IMAGE_SIZE_LIMIT")
            mapOf("page" to index+1,"mimeType" to "image/jpeg","data" to Base64.getEncoder().encodeToString(data))
        }
        return mapOf("state" to "ready","pageCount" to pages.size,"images" to pages)
    }
    private fun word(bytes:ByteArray):Map<String,Any?> {
        var count=0;var total=0L;var xml:ByteArray?=null
        ZipInputStream(bytes.inputStream()).use{zip->var entry=zip.nextEntry
            while(entry!=null){if(++count>200||entry.name.startsWith('/')||".." in entry.name.split('/'))throw Limit()
                val content=zip.readNBytes(20*1024*1024+1);total+=content.size;if(total>20*1024*1024)throw Limit()
                if(entry.name=="word/document.xml"){if(xml!=null)throw Limit();xml=content};entry=zip.nextEntry}}
        val data=xml?:return manual("WORD_DOCUMENT_MISSING")
        val factory=XMLInputFactory.newFactory().apply{setProperty(XMLInputFactory.SUPPORT_DTD,false);setProperty("javax.xml.stream.isSupportingExternalEntities",false)}
        val reader=factory.createXMLStreamReader(data.inputStream());val text=StringBuilder();var inText=false
        try{while(reader.hasNext()){when(reader.next()){
            XMLStreamConstants.DTD->return manual("WORD_XML_INVALID")
            XMLStreamConstants.START_ELEMENT->{inText=reader.localName=="t";if(reader.localName=="tab")text.append(' ')}
            XMLStreamConstants.CHARACTERS->if(inText)text.append(reader.text)
            XMLStreamConstants.END_ELEMENT->{if(reader.localName=="t")inText=false;if(reader.localName=="p")text.append('\n')}
        };if(text.length>60000)throw Limit()}}finally{reader.close()}
        val blocks=text.toString().split('\n').map{it.trim()}.filter{it.isNotBlank()}.mapIndexed{i,t->mapOf("id" to "p${i+1}","text" to t)}
        return if(blocks.isEmpty())manual("NO_EXTRACTABLE_WORD_TEXT")else mapOf("state" to "ready","textBlocks" to blocks,"textAvailable" to true)
    }
    fun manual(reason:String)=mapOf<String,Any?>("state" to "needs_manual","reason" to reason)+(if(reason=="PDF_PASSWORD_REQUIRED")mapOf("message" to "PDF需要打开密码，当前无法读取或转图。请使用正确密码解锁后重新上传。")else emptyMap())
    @JvmStatic fun main(args:Array<String>){
        if(args.size!=3)return
        val result=try{read(args[0],Files.newInputStream(Path.of(args[1])).use{it.readNBytes(ResumeFileLimits.MAX_BYTES+1)})}catch(_:Exception){manual("DOCUMENT_UNREADABLE")}
        Files.writeString(Path.of(args[2]),ObjectMapper().writeValueAsString(result))
    }
}
