package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.mail.*
import jakarta.mail.*
import org.eclipse.angus.mail.imap.IMAPFolder
import org.eclipse.angus.mail.imap.IMAPMessage
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.net.InetAddress
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

/** Actual Angus client against an isolated wire fixture; no real mailbox or credentials. */
class MailImapProtocolTest {
    internal class Fixture:AutoCloseable {
        val server=ServerSocket(0,1,InetAddress.getLoopbackAddress())
        val commands=CopyOnWriteArrayList<String>()
        private val executor=Executors.newSingleThreadExecutor()
        private val text="您好，个人简历见附件。".toByteArray()
        private val pdf="JVBERi0xLjcKc3ludGhldGljCg==".toByteArray()
        val task=executor.submit {
            server.accept().use{socket->socket.soTimeout=10000
                val reader=socket.getInputStream().bufferedReader();val out=socket.getOutputStream()
                fun line(value:String){out.write((value+"\r\n").toByteArray());out.flush()}
                fun literal(tag:String,section:String,bytes:ByteArray,partial:Boolean){line("* 1 FETCH (UID 7 BODY[$section]${if(partial)"<0>"else""} {${bytes.size}}");out.write(bytes);line(")");line("$tag OK FETCH completed")}
                line("* OK synthetic IMAP server")
                while(true){val command=reader.readLine()?:break;commands+=command;val tag=command.substringBefore(' ');val rest=command.substringAfter(' ').uppercase()
                    when{
                        rest.startsWith("CAPABILITY")->{line("* CAPABILITY IMAP4rev1");line("$tag OK capability")}
                        rest.startsWith("LOGIN")||rest.startsWith("NOOP")->line("$tag OK accepted")
                        rest.startsWith("EXAMINE")-> {line("* 1 EXISTS");line("* FLAGS (\\Seen)");line("* OK [UIDVALIDITY 123] valid");line("* OK [UIDNEXT 8] next");line("* OK [PERMANENTFLAGS ()] read only");line("$tag OK [READ-ONLY] opened")}
                        rest.contains("FETCH")&&rest.contains("ENVELOPE")->{
                            val title=jakarta.mail.internet.MimeUtility.encodeText("本次登录验证码","UTF-8","B")
                            line("* 1 FETCH (UID 7 ENVELOPE (\"Tue, 20 Oct 2026 08:00:00 +0000\" \"$title\" NIL NIL NIL NIL NIL NIL NIL \"<synthetic@example.test>\") INTERNALDATE \"20-Oct-2026 08:00:00 +0000\" RFC822.SIZE 200)")
                            if(rest.contains("HEADER.FIELDS"))literal(tag,"HEADER.FIELDS (MESSAGE-ID)","Message-ID: <synthetic@example.test>\r\n\r\n".toByteArray(),false)else line("$tag OK envelope")
                        }
                        rest.contains("FETCH")&&rest.contains("BODYSTRUCTURE")->{line("* 1 FETCH (UID 7 BODYSTRUCTURE ((\"TEXT\" \"PLAIN\" (\"CHARSET\" \"UTF-8\") NIL NIL \"8BIT\" ${text.size} 1 NIL NIL NIL)(\"APPLICATION\" \"PDF\" (\"NAME\" \"resume.pdf\") NIL NIL \"BASE64\" ${pdf.size} NIL (\"ATTACHMENT\" (\"FILENAME\" \"resume.pdf\")) NIL) \"MIXED\" (\"BOUNDARY\" \"x\") NIL NIL))");line("$tag OK structure")}
                        rest.contains("FETCH")&&rest.contains("BODY.PEEK[1]")->literal(tag,"1",text,rest.contains("<"))
                        rest.contains("FETCH")&&rest.contains("BODY.PEEK[2]")->literal(tag,"2",pdf,rest.contains("<"))
                        rest.contains("FETCH")-> {line("* 1 FETCH (UID 7)");line("$tag OK fetched")}
                        rest.startsWith("CLOSE")||rest.startsWith("UNSELECT")->line("$tag OK closed")
                        rest.startsWith("LOGOUT")-> {line("* BYE closed");line("$tag OK logout");break}
                        else->line("$tag BAD unsupported")
                    }
                }
            }
        }
        fun open():MailImapSession {
            // Plaintext is limited to this local fixture; production exposes only TLS and an allowlist.
            val props=Properties().apply{setProperty("mail.imap.peek","true");setProperty("mail.imap.auth.plain.disable","true");setProperty("mail.imap.auth.login.disable","true");setProperty("mail.imap.timeout","5000")}
            val store=Session.getInstance(props).getStore("imap");store.connect("127.0.0.1",server.localPort,"synthetic","not-a-real-credential")
            val folder=store.getFolder("INBOX") as IMAPFolder;folder.open(Folder.READ_ONLY);return MailImapSession(store,folder)
        }
        override fun close(){server.close();executor.shutdownNow()}
    }
    @Test fun `a definite negative title needs headers only and never requests body structure or body parts`() {
        Fixture().use{fixture->fixture.open().use{session->
            val message=session.headers(1,7).single()
            assertEquals("non_resume",MailTitleRules.judge(message.subject).decision)
            assertEquals("<synthetic@example.test>",message.getHeader("Message-ID").single())
            assertFalse(fixture.commands.any{it.contains("BODYSTRUCTURE")||Regex("BODY\\.PEEK\\[[12]\\]").containsMatchIn(it)})
        };fixture.task.get(5,TimeUnit.SECONDS)}
    }
    @Test fun `actual body and attachment reads use PEEK in an examined mailbox without flag writes`() {
        Fixture().use{fixture->fixture.open().use{session->
            assertEquals(123L,session.validity);val message=session.message(7)!!
            assertTrue(MailMime.body(message).text.contains("简历见附件"))
            assertFalse(fixture.commands.any{it.contains("BODY.PEEK[2]")},"Reading the body must not download the attachment")
            val file=MailMime.attachments(message).single();assertTrue(MailMime.bytes(file).first.decodeToString().startsWith("%PDF-"))
        }
            fixture.task.get(5,TimeUnit.SECONDS)
            assertTrue(fixture.commands.any{it.contains("EXAMINE")})
            assertTrue(fixture.commands.any{it.contains("BODY.PEEK[1]")})
            assertTrue(fixture.commands.any{it.contains("BODY.PEEK[2]")})
            assertFalse(fixture.commands.any{Regex(" (STORE|MOVE|COPY|EXPUNGE|APPEND|SELECT) ").containsMatchIn(it)})
        }
    }
}
