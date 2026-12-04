package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.logging.FailureLog

import com.fasterxml.jackson.databind.ObjectMapper
import org.noear.solon.annotation.Component
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile

@Component
class ResumeDocuments {
    fun inspect(extension:String,bytes:ByteArray):Map<String,Any?> {
        val base=Path.of(".local/resume-work").toAbsolutePath();Files.createDirectories(base);Files.setPosixFilePermissions(base,PosixFilePermissions.fromString("rwx------"))
        val dir=Files.createTempDirectory(base,"read-");Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwx------"))
        val input=dir.resolve("source");val output=dir.resolve("result.json")
        var process:Process?=null
        try {
            if(bytes.size !in 1..ResumeFileLimits.MAX_BYTES)return ResumeDocumentWorker.manual("FILE_SIZE_LIMIT")
            Files.write(input,bytes);Files.setPosixFilePermissions(input,PosixFilePermissions.fromString("rw-------"))
            Files.createFile(output);Files.setPosixFilePermissions(output,PosixFilePermissions.fromString("rw-------"))
            val classpath=System.getProperty("java.class.path")
            val paths=classpath.split(java.io.File.pathSeparator)
            val launcher=paths.size==1 && paths[0].endsWith(".jar") && JarFile(paths[0]).use{it.getJarEntry("org/noear/solon/loader/PropertiesLauncher.class")!=null}
            val worker=ResumeDocumentWorker::class.java.name
            val fontCache=base.resolve("font-cache");Files.createDirectories(fontCache)
            val command=mutableListOf(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-Xmx256m","-Djava.awt.headless=true","-Dpdfbox.fontcache=$fontCache")
            if(launcher)command+="-Dloader.main=$worker"
            command+=listOf("-cp",classpath,if(launcher)"org.noear.solon.loader.PropertiesLauncher"else worker,extension,input.toString(),output.toString())
            val builder=ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
            // Do not forward provider credentials or user JVM options to the document reader.
            builder.environment().clear()
            process=builder.start()
            if(!process.waitFor(15,TimeUnit.SECONDS)){process.destroyForcibly();process.waitFor(3,TimeUnit.SECONDS);return ResumeDocumentWorker.manual("DOCUMENT_TIMEOUT")}
            val outputLimit=if(extension=="pdf-images")ResumeFileLimits.MAX_BYTES.toLong()*4/3+512*1024 else 512L*1024
            if(process.exitValue()!=0 || Files.size(output)>outputLimit)return ResumeDocumentWorker.manual("DOCUMENT_UNREADABLE")
            return ObjectMapper().readValue(Files.readString(output),Map::class.java).entries.associate{it.key.toString() to it.value}
        }catch(e:Exception){FailureLog.warn("resume.document.inspect.failed",e,"extension" to extension);return ResumeDocumentWorker.manual("DOCUMENT_UNREADABLE")}
        finally{process?.takeIf{it.isAlive}?.destroyForcibly();Files.deleteIfExists(input);Files.deleteIfExists(output);Files.deleteIfExists(dir)}
    }
}
