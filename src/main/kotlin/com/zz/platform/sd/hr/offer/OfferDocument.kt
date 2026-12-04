package com.zz.platform.sd.hr.offer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import java.security.MessageDigest
import java.util.Base64
import javax.imageio.ImageIO

/** The server accepts a bounded document schema, never arbitrary HTML/CSS or network images. */
object OfferDocument {
    const val FORMAT="tiptap-json-v1"
    const val RENDERER="offer-doc-v1"
    private val types=setOf("doc","paragraph","heading","codeBlock","text","hardBreak","bulletList","orderedList","listItem","blockquote","horizontalRule","table","tableRow","tableCell","tableHeader","image","offerVariable","pageBreak")
    private val marks=setOf("bold","italic","underline","strike","textStyle","highlight","link","code")
    private val token=Regex("\\{\\{\\s*([A-Za-z][A-Za-z0-9]*)\\s*}}")
    fun map(value:Any?):Map<String,Any?> = if(value is Map<*,*>)value.entries.associate{it.key.toString() to it.value}else emptyMap()
    fun children(node:Map<String,Any?>):List<Map<String,Any?>> = (node["content"] as? List<*>)?.map{map(it)}.orEmpty()
    fun plain(text:String):Map<String,Any?> {
        val rows:List<Map<String,Any?>> = text.split('\n').map{line->
            val content:List<Map<String,Any?>> = if(line.isEmpty())emptyList()else listOf(mapOf("type" to "text","text" to line))
            mapOf("type" to "paragraph","content" to content)
        }
        return mapOf("type" to "doc","content" to rows)
    }

    fun read(input:Any?,fallback:String="",normaliseVariables:Boolean=true):Map<String,Any?> {
        if(input==null){if(fallback.length>30000)JobRules.fail("文书正文不能超过30000字",400);return plain(fallback)}
        if(input !is Map<*,*> || RecruitmentDb.encode(input).length>6_000_000)JobRules.fail("文书结构无效或超过大小限制",400)
        var count=0;var imageBytes=0
        fun clean(raw:Any?,depth:Int):Map<String,Any?> {
            if(depth>24||++count>10000)JobRules.fail("文书层级或节点过多",400)
            val n=map(raw);val type=n["type"]?.toString()?:""
            if(type !in types)JobRules.fail("文书含不支持的节点：$type",400)
            val out=linkedMapOf<String,Any?>("type" to type);val a=map(n["attrs"]);val attrs=linkedMapOf<String,Any?>()
            if(type=="text") {val text=n["text"]?.toString().orEmpty();if(text.length>30000)JobRules.fail("单段文字过长",400);out["text"]=text}
            if(type=="heading")attrs["level"]=a["level"]?.toString()?.toIntOrNull()?.coerceIn(1,6)?:2
            if(type in setOf("heading","paragraph")) {
                a["textAlign"]?.toString()?.takeIf{it in setOf("left","center","right","justify")}?.let{attrs["textAlign"]=it}
                a["indent"]?.toString()?.toIntOrNull()?.coerceIn(0,6)?.let{attrs["indent"]=it}
            }
            if(type=="orderedList")attrs["start"]=a["start"]?.toString()?.toIntOrNull()?.coerceIn(1,10000)?:1
            if(type in setOf("tableCell","tableHeader")){
                for(key in listOf("colspan","rowspan"))attrs[key]=a[key]?.toString()?.toIntOrNull()?.coerceIn(1,20)?:1
                (a["colwidth"] as? List<*>)?.take(20)?.mapNotNull{it?.toString()?.toIntOrNull()?.coerceIn(24,1200)}?.let{attrs["colwidth"]=it}
            }
            if(type=="image") {
                val src=a["src"]?.toString().orEmpty();val bytes=image(src);imageBytes+=bytes.size
                if(imageBytes>4*1024*1024)JobRules.fail("文书图片合计不能超过4MB",400)
                attrs["src"]=src;attrs["alt"]=a["alt"]?.toString().orEmpty().take(160)
                attrs["width"]=a["width"]?.toString()?.removeSuffix("px")?.toIntOrNull()?.coerceIn(24,640)?:320
            }
            if(type=="offerVariable") {
                val key=a["key"]?.toString().orEmpty();if(key !in OfferRules.variables)JobRules.fail("未知模板变量：$key",400);attrs["key"]=key
            }
            if(attrs.isNotEmpty())out["attrs"]=attrs
            (n["marks"] as? List<*>)?.let{ms->out["marks"]=ms.map{rawMark->
                val m=map(rawMark);val name=m["type"]?.toString().orEmpty();if(name !in marks)JobRules.fail("文书含不支持的文字样式",400)
                val ma=map(m["attrs"]);val safe=linkedMapOf<String,Any?>()
                if(name=="textStyle") {
                    colour(ma["color"])?.let{safe["color"]=it}
                    ma["fontFamily"]?.toString()?.trim('"','\'')?.takeIf{it in setOf("Arial","Calibri","SimSun","SimHei","Microsoft YaHei","Noto Sans CJK SC","Noto Serif CJK SC")}?.let{safe["fontFamily"]=it}
                    ma["fontSize"]?.toString()?.takeIf{Regex("(9|10|11|12|14|16|18|20|24|28|32|36)pt").matches(it)}?.let{safe["fontSize"]=it}
                }
                if(name=="highlight")colour(ma["color"])?.let{safe["color"]=it}
                if(name=="link") {
                    val href=ma["href"]?.toString().orEmpty();if(href.length>1000||!Regex("(?i)^(https?://|mailto:)[^\\s<>]+$").matches(href))JobRules.fail("文书链接只支持HTTP、HTTPS或邮箱",400)
                    safe["href"]=href
                }
                mapOf("type" to name)+(if(safe.isEmpty())emptyMap()else mapOf("attrs" to safe))
            }.distinct()}
            if(n["content"]!=null){val list=n["content"] as? List<*>?:JobRules.fail("文书子节点无效",400);out["content"]=list.map{clean(it,depth+1)}}
            return out
        }
        val cleaned=clean(input,0);val result=if(normaliseVariables)normalise(cleaned)else cleaned;if(result["type"]!="doc")JobRules.fail("文书根节点无效",400)
        validateStructure(result)
        if(text(result).length>30000)JobRules.fail("文书正文不能超过30000字",400)
        return result
    }
    private fun validateStructure(n:Map<String,Any?>) {
        val type=n["type"].toString();val cs=children(n)
        val allowed=when(type){"doc","blockquote","listItem","tableCell","tableHeader"->setOf("paragraph","heading","codeBlock","bulletList","orderedList","blockquote","table","image","horizontalRule","pageBreak");"paragraph","heading","codeBlock"->setOf("text","hardBreak","offerVariable");"bulletList","orderedList"->setOf("listItem");"table"->setOf("tableRow");"tableRow"->setOf("tableCell","tableHeader");else->emptySet()}
        if(cs.any{it["type"] !in allowed}||type=="doc"&&cs.isEmpty())JobRules.fail("文书节点嵌套无效",400)
        cs.forEach{validateStructure(it)}
    }
    private fun colour(raw:Any?):String? {
        val value=raw?.toString().orEmpty()
        if(Regex("#[0-9a-fA-F]{6}").matches(value))return value.lowercase()
        val rgb=Regex("rgb\\((\\d{1,3}),\\s*(\\d{1,3}),\\s*(\\d{1,3})\\)").matchEntire(value)?:return null
        val values=rgb.groupValues.drop(1).map{it.toInt()};return if(values.all{it in 0..255})"#"+values.joinToString(""){"%02x".format(it)}else null
    }
    /** Office may split {{variable}} across styled runs. Resolve its full span without dropping surrounding marks. */
    private fun normalise(node:Map<String,Any?>):Map<String,Any?> {
        if(!node.containsKey("content"))return node
        val source=children(node).map{normalise(it)};val output=mutableListOf<Map<String,Any?>>()
        var i=0
        while(i<source.size){
            if(source[i]["type"]!="text"){output+=source[i++];continue}
            val group=mutableListOf<Map<String,Any?>>()
            while(i<source.size&&source[i]["type"]=="text")group+=source[i++]
            val combined=group.joinToString(""){it["text"].toString()};var cursor=0
            fun slice(from:Int,to:Int){var offset=0;for(n in group){val text=n["text"].toString();val start=maxOf(0,from-offset);val end=minOf(text.length,to-offset);if(end>start)output+=n+("text" to text.substring(start,end));offset+=text.length}}
            for(match in token.findAll(combined)){
                val key=match.groupValues[1];if(key !in OfferRules.variables)continue
                slice(cursor,match.range.first)
                var offset=0;val marks=group.firstOrNull{n->val hit=match.range.first<offset+n["text"].toString().length;offset+=n["text"].toString().length;hit}?.get("marks")
                output+=mapOf("type" to "offerVariable","attrs" to mapOf("key" to key))+(marks?.let{mapOf("marks" to it)}?:emptyMap())
                cursor=match.range.last+1
            }
            slice(cursor,combined.length)
        }
        return node+("content" to output)
    }
    fun image(src:String):ByteArray {
        val m=Regex("^data:image/(png|jpeg);base64,([A-Za-z0-9+/=]+)$").matchEntire(src)?:JobRules.fail("图片须为上传或粘贴的PNG/JPEG，不能引用外部地址",400)
        if(src.length>1_500_000)JobRules.fail("单张图片不能超过1MB",400)
        val bytes=try{Base64.getDecoder().decode(m.groupValues[2])}catch(e:Exception){JobRules.fail("图片数据无效",400)}
        if(bytes.size>1024*1024)JobRules.fail("单张图片不能超过1MB",400)
        val decoded=try{ImageIO.createImageInputStream(bytes.inputStream()).use{stream->val readers=ImageIO.getImageReaders(stream);if(!readers.hasNext())JobRules.fail("图片格式无效",400);val reader=readers.next();try{reader.input=stream;if(reader.getWidth(0).toLong()*reader.getHeight(0)>20_000_000)JobRules.fail("图片尺寸过大",400);reader.formatName.lowercase()}finally{reader.dispose()}}}catch(e:com.zz.platform.sd.core.exception.ZZException){throw e}catch(e:Exception){JobRules.fail("图片无法读取",400)}
        if(decoded !in setOf("png","jpeg","jpg")||(m.groupValues[1]=="png")!=(decoded=="png"))JobRules.fail("图片格式无效",400)
        return bytes
    }
    fun text(n:Map<String,Any?>):String=when(n["type"]){"text"->n["text"].toString();"offerVariable"->"{{${map(n["attrs"])["key"]}}}";"hardBreak"->"\n";"image"->map(n["attrs"])["alt"]?.toString().orEmpty();else->children(n).joinToString(if(n["type"] in setOf("paragraph","heading","codeBlock"))""else"\n"){text(it)}}
    fun variables(n:Map<String,Any?>):List<String> = (token.findAll(text(n)).map{it.groupValues[1]}.toList()).distinct().also{if(it.any{k->k !in OfferRules.variables})JobRules.fail("文书含未知变量",400)}
    fun render(n:Map<String,Any?>,values:Map<String,Any?>,complete:Boolean):Map<String,Any?> {
        fun resolve(node:Map<String,Any?>):Map<String,Any?> {
            if(node["type"]=="offerVariable")return mapOf("type" to "text","text" to OfferRules.render("{{${map(node["attrs"])["key"]}}}",values,complete))+(node["marks"]?.let{mapOf("marks" to it)}?:emptyMap())
            if(node["type"]=="text")return node+("text" to if(node["text"].toString().contains("{{"))OfferRules.render(node["text"].toString(),values,complete)else node["text"])
            return node+(if(node.containsKey("content"))mapOf("content" to children(node).map{resolve(it)})else emptyMap())
        }
        return resolve(n)
    }
    fun hash(n:Map<String,Any?>):String=MessageDigest.getInstance("SHA-256").digest(RecruitmentDb.encode(n).toByteArray()).joinToString(""){"%02x".format(it)}
    fun esc(s:Any?):String=s?.toString().orEmpty().replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;")
    fun html(n:Map<String,Any?>):String {
        val a=map(n["attrs"]);val inner=children(n).joinToString(""){html(it)};val type=n["type"]
        if(type=="text") {
            var value=esc(n["text"])
            for(m in (n["marks"] as? List<*>).orEmpty().map{map(it)}) {
                val ma=map(m["attrs"]);value=when(m["type"]){"bold"->"<strong>$value</strong>";"italic"->"<em>$value</em>";"underline"->"<u>$value</u>";"strike"->"<s>$value</s>";"code"->"<code>$value</code>";"link"->"<a href=\"${esc(ma["href"])}\" rel=\"noopener noreferrer\">$value</a>";"highlight"->"<mark style=\"background-color:${esc(ma["color"]?:"#fff59d")}\">$value</mark>";"textStyle"->"<span style=\"${listOf("color","fontFamily","fontSize").mapNotNull{k->ma[k]?.let{v->"${when(k){"fontFamily"->"font-family";"fontSize"->"font-size";else->k}}:${esc(v)}"}}.joinToString(";")}\">$value</span>";else->value}
            };return value
        }
        val style=listOfNotNull(a["textAlign"]?.let{"text-align:${esc(it)}"},a["indent"]?.let{"margin-left:${it.toString().toInt()*24}px"}).joinToString(";")
        return when(type){"doc"->inner;"paragraph"->"<p style=\"$style\">${inner.ifEmpty{"<br>"}}</p>";"heading"->"<h${a["level"]} style=\"$style\">$inner</h${a["level"]}>";"codeBlock"->"<pre><code>$inner</code></pre>";"hardBreak"->"<br>";"bulletList"->"<ul>$inner</ul>";"orderedList"->"<ol start=\"${a["start"]}\">$inner</ol>";"listItem"->"<li>$inner</li>";"blockquote"->"<blockquote>$inner</blockquote>";"horizontalRule"->"<hr>";"pageBreak"->"<div class=\"offer-page-break\"></div>";"table"->"<table><tbody>$inner</tbody></table>";"tableRow"->"<tr>$inner</tr>";"tableCell","tableHeader"->{val tag=if(type=="tableHeader")"th"else"td";"<$tag colspan=\"${a["colspan"]}\" rowspan=\"${a["rowspan"]}\">$inner</$tag>"};"image"->"<img src=\"${esc(a["src"])}\" alt=\"${esc(a["alt"])}\" width=\"${a["width"]}\">";"offerVariable"->"<span class=\"offer-variable\">〔${esc(OfferRules.variables[a["key"]])}〕</span>";else->""}
    }
}
