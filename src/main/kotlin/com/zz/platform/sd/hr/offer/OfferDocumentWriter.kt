package com.zz.platform.sd.hr.offer

import org.apache.poi.xwpf.usermodel.*
import org.apache.poi.util.Units
import org.openxmlformats.schemas.wordprocessingml.x2006.main.*
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Deterministic Word layout. PDF is converted from this exact Word file. */
object OfferDocumentWriter {
    fun docx(document:Map<String,Any?>,draft:Boolean,title:String):ByteArray = XWPFDocument().use { word->
        val sect=word.document.body.addNewSectPr();val size=sect.addNewPgSz();size.w=BigInteger.valueOf(11906);size.h=BigInteger.valueOf(16838)
        val margins=sect.addNewPgMar();margins.top=BigInteger.valueOf(1134);margins.bottom=BigInteger.valueOf(1134);margins.left=BigInteger.valueOf(1134);margins.right=BigInteger.valueOf(1134)
        word.properties.coreProperties.title=title.take(120)
        val footer=word.createFooter(org.apache.poi.wp.usermodel.HeaderFooterType.DEFAULT)
        footer.createParagraph().apply{alignment=ParagraphAlignment.CENTER;createRun().apply{setFontFamily("Noto Sans CJK SC");fontSize=9;setText(if(draft)"草稿 · 仅供内部预览    "else "")};getCTP().addNewFldSimple().instr="PAGE"}
        if(draft)word.createHeader(org.apache.poi.wp.usermodel.HeaderFooterType.DEFAULT).createParagraph().apply{alignment=ParagraphAlignment.RIGHT;createRun().apply{color="94A3B8";setFontFamily("Noto Sans CJK SC");fontSize=10;setText("草稿 / 模板预览")}}
        fun run(paragraph:XWPFParagraph,node:Map<String,Any?>) {
            val link=(node["marks"] as? List<*>)?.map{OfferDocument.map(it)}?.firstOrNull{it["type"]=="link"};val r=if(link==null)paragraph.createRun()else paragraph.createHyperlinkRun(OfferDocument.map(link["attrs"])["href"].toString());r.setFontFamily("Noto Sans CJK SC");r.fontSize=12
            for(mark in (node["marks"] as? List<*>).orEmpty().map{OfferDocument.map(it)}) {
                val a=OfferDocument.map(mark["attrs"])
                when(mark["type"]){"bold"->r.isBold=true;"italic"->r.isItalic=true;"underline"->r.underline=UnderlinePatterns.SINGLE;"strike"->r.isStrikeThrough=true;"code"->r.setFontFamily("Courier New");"textStyle"->{a["color"]?.let{r.color=it.toString().removePrefix("#")};a["fontSize"]?.let{r.fontSize=it.toString().removeSuffix("pt").toInt()};a["fontFamily"]?.let{r.setFontFamily(it.toString())}};"highlight"->{r.setTextHighlightColor("yellow")}}
            }
            when(node["type"]){"hardBreak"->r.addBreak();else->r.setText(OfferDocument.text(node))}
        }
        fun image(p:XWPFParagraph,node:Map<String,Any?>) {
            val a=OfferDocument.map(node["attrs"]);val bytes=OfferDocument.image(a["src"].toString())
            val picture=javax.imageio.ImageIO.read(bytes.inputStream());val width=(a["width"]?.toString()?.toIntOrNull()?:320).coerceAtMost(600);val height=(picture.height.toDouble()/picture.width*width).toInt().coerceAtLeast(1)
            p.createRun().addPicture(bytes.inputStream(),if(a["src"].toString().startsWith("data:image/png"))Document.PICTURE_TYPE_PNG else Document.PICTURE_TYPE_JPEG,"image",Units.toEMU(width.toDouble()),Units.toEMU(height.toDouble()))
        }
        fun paragraph(body:IBody):XWPFParagraph=when(body){is XWPFDocument->body.createParagraph();is XWPFTableCell->body.addParagraph();else->error("Unsupported document body")}
        fun numbering(ordered:Boolean,start:Int=1):BigInteger {
            val numbering=word.numbering?:word.createNumbering();val id=BigInteger.valueOf(numbering.abstractNums.size.toLong()+1)
            val abstract=CTAbstractNum.Factory.newInstance();abstract.abstractNumId=id
            val lvl=abstract.addNewLvl();lvl.ilvl=BigInteger.ZERO;lvl.addNewStart().`val`=BigInteger.valueOf(start.toLong());lvl.addNewNumFmt().`val`=if(ordered)STNumberFormat.DECIMAL else STNumberFormat.BULLET;lvl.addNewLvlText().`val`=if(ordered)"%1."else "•"
            lvl.addNewPPr().addNewInd().apply{left=BigInteger.valueOf(360);hanging=BigInteger.valueOf(180)}
            return numbering.addNum(numbering.addAbstractNum(XWPFAbstractNum(abstract)))
        }
        fun blocks(body:IBody,nodes:List<Map<String,Any?>>,depth:Int=0,numId:BigInteger?=null) {
            for(node in nodes) {
                val type=node["type"];val attrs=OfferDocument.map(node["attrs"]);val children=OfferDocument.children(node)
                when(type){
                    "paragraph","heading","codeBlock"->{val p=paragraph(body);p.spacingAfter=120;p.setSpacingBetween(1.5)
                        p.alignment=when(attrs["textAlign"]){"center"->ParagraphAlignment.CENTER;"right"->ParagraphAlignment.RIGHT;"justify"->ParagraphAlignment.BOTH;else->ParagraphAlignment.LEFT}
                        p.indentationLeft=depth*360+(attrs["indent"]?.toString()?.toIntOrNull()?:0)*360
                        if(numId!=null){p.numID=numId;p.setNumILvl(BigInteger.ZERO)}
                        if(type=="heading"){p.isKeepNext=true;p.spacingBefore=200}
                        for(child in children){run(p,child);if(type=="heading")p.runs.last().apply{isBold=true;fontSize=when(attrs["level"]?.toString()){ "1"->24;"2"->18;else->14}}}
                    }
                    "image"->image(paragraph(body),node)
                    "pageBreak"->paragraph(body).createRun().addBreak(BreakType.PAGE)
                    "horizontalRule"->paragraph(body).borderBottom=Borders.SINGLE
                    "blockquote"->blocks(body,children,depth+1)
                    "bulletList","orderedList"->{val number=numbering(type=="orderedList",attrs["start"]?.toString()?.toIntOrNull()?:1);for(item in children){val content=OfferDocument.children(item);content.forEachIndexed{i,c->blocks(body,listOf(c),depth+1,if(i==0)number else null)}}}
                    "table"->{
                        val rows=children;val cols=rows.maxOfOrNull{r->OfferDocument.children(r).sumOf{c->(OfferDocument.map(c["attrs"])["colspan"]?.toString()?.toIntOrNull()?:1)}}?:1
                        if(cols>20||rows.size>200)error("表格过大")
                        val table=when(body){is XWPFDocument->body.createTable(rows.size.coerceAtLeast(1),cols);is XWPFTableCell->XWPFTable(body.ctTc.addNewTbl(),body,rows.size.coerceAtLeast(1),cols).also{body.insertTable(body.bodyElements.size,it)};else->error("Table body")}
                        if(table.numberOfRows==0)repeat(rows.size){table.createRow()}
                        val availableWidth=if(body is XWPFTableCell&&body.width>0)body.width else 9638;table.width=availableWidth;val occupied=mutableSetOf<Pair<Int,Int>>();val horizontal=mutableMapOf<Int,MutableSet<Int>>()
                        rows.forEachIndexed{ri,row->val tr=table.getRow(ri)?:table.createRow();tr.setCantSplitRow(true);if(ri==0&&OfferDocument.children(row).all{it["type"]=="tableHeader"})tr.isRepeatHeader=true
                            var ci=0
                            for(cellNode in OfferDocument.children(row)){
                                while((ri to ci) in occupied)ci++
                                val ca=OfferDocument.map(cellNode["attrs"]);val span=ca["colspan"]?.toString()?.toIntOrNull()?:1;val rowspan=ca["rowspan"]?.toString()?.toIntOrNull()?:1
                                val cell=tr.getCell(ci)?:tr.addNewTableCell();cell.setWidth((availableWidth/cols*span).toString());val pr=cell.ctTc.tcPr?:cell.ctTc.addNewTcPr();if(span>1)pr.addNewGridSpan().`val`=BigInteger.valueOf(span.toLong());if(rowspan>1)pr.addNewVMerge().`val`=STMerge.RESTART
                                if(cellNode["type"]=="tableHeader")cell.color="EFF6FF"
                                cell.removeParagraph(0);blocks(cell,OfferDocument.children(cellNode));if(cell.paragraphs.isEmpty()||OfferDocument.children(cellNode).lastOrNull()?.get("type")=="table")cell.addParagraph()
                                for(rr in ri+1 until (ri+rowspan).coerceAtMost(rows.size))for(cc in ci until ci+span){occupied+=rr to cc;val continuation=table.getRow(rr)?.getCell(cc);if(cc==ci){val props=continuation?.ctTc?.tcPr?:continuation?.ctTc?.addNewTcPr();props?.addNewVMerge()?.`val`=STMerge.CONTINUE;if(span>1)props?.addNewGridSpan()?.`val`=BigInteger.valueOf(span.toLong())}else horizontal.getOrPut(rr){mutableSetOf()}.add(cc)}
                                for(cc in ci+1 until ci+span){occupied+=ri to cc;horizontal.getOrPut(ri){mutableSetOf()}.add(cc)}
                                ci+=span
                            }
                        }
                        // Remove surplus physical cells covered by horizontal spans, keeping vertical continuations.
                        horizontal.forEach{(row,indices)->indices.sortedDescending().forEach{table.getRow(row).removeCell(it)}}
                    }
                    else->blocks(body,children,depth)
                }
            }
        }
        blocks(word,OfferDocument.children(document))
        ByteArrayOutputStream().use{word.write(it);it.toByteArray()}
    }
    fun pdf(docx:Path,output:Path,executable:String) {
        val profile=Files.createDirectory(output.resolve("profile"));val log=output.resolve("conversion.log")
        val config=output.resolve("fonts.conf");val cache=Files.createDirectory(output.resolve("font-cache"))
        val custom=System.getProperty("hr.document.font-dir")?:System.getenv("HR_DOCUMENT_FONT_DIR")
        val dirs=if(!custom.isNullOrBlank())listOf(custom)else if(System.getProperty("os.name").contains("Mac",true))listOf("/System/Library/Fonts","/System/Library/Fonts/Supplemental","/Library/Fonts")else listOf("/usr/share/fonts","/usr/local/share/fonts")
        Files.writeString(config,"<?xml version=\"1.0\"?><!DOCTYPE fontconfig SYSTEM \"fonts.dtd\"><fontconfig>"+dirs.joinToString(""){"<dir>${OfferDocument.esc(it)}</dir>"}+"<cachedir>${OfferDocument.esc(cache)}</cachedir><alias><family>sans-serif</family><prefer><family>Noto Sans CJK SC</family><family>Arial Unicode MS</family></prefer></alias></fontconfig>")
        val builder=ProcessBuilder(executable,"-env:UserInstallation=${profile.toUri()}","--headless","--norestore","--convert-to","pdf:writer_pdf_Export","--outdir",output.toString(),docx.toString()).redirectErrorStream(true).redirectOutput(log.toFile())
        builder.environment()["FONTCONFIG_FILE"]=config.toString()
        val process=builder.start()
        try{if(!process.waitFor(45,TimeUnit.SECONDS)){process.destroyForcibly();process.waitFor(5,TimeUnit.SECONDS);error("PDF转换超时")};if(process.exitValue()!=0||!Files.isRegularFile(output.resolve(docx.fileName.toString().removeSuffix(".docx")+".pdf")))error("PDF转换失败，请检查LibreOffice与字体配置")}
        finally{if(process.isAlive)process.destroyForcibly()}
    }
}
