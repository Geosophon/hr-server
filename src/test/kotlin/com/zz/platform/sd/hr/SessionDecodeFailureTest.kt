package com.zz.platform.sd.hr

import com.esotericsoftware.kryo.KryoException
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.logging.RequestFailureLogging
import com.zz.platform.sd.hr.security.SessionDecodeFailure
import org.noear.solon.core.handle.ContextEmpty
import org.noear.solon.core.route.RouterInterceptorChain
import org.redisson.client.RedisException
import kotlin.test.*

class SessionDecodeFailureTest {
    private fun redisFailure(cause: Throwable, method: String = "readSession") =
        RedisException("Unexpected exception while processing command", cause).apply {
            stackTrace = arrayOf(StackTraceElement(
                "com.zz.platform.sd.auth.tool.SessionToolImpl", method, "session.kt", 234))
        }

    @Test fun `unreadable cached session returns 401 without exposing cache data`() {
        val failure = redisFailure(KryoException("private cached value", ClassNotFoundException("axf")))
        val result = assertFailsWith<ZZException> {
            RequestFailureLogging().doIntercept(ContextEmpty(), null, RouterInterceptorChain { _, _ -> throw failure })
        }
        assertEquals(401, result.code)
        assertEquals("登录状态已失效，请重新登录", result.message)
        assertNull(result.cause)
    }

    @Test fun `Redis connection and server failures remain service errors`() {
        for (cause in listOf(java.net.ConnectException("unavailable"), IllegalStateException("WRONGTYPE"))) {
            val failure = redisFailure(cause)
            assertFalse(SessionDecodeFailure.matches(failure))
            val result = assertFailsWith<RedisException> {
                RequestFailureLogging().doIntercept(ContextEmpty(), null, RouterInterceptorChain { _, _ -> throw failure })
            }
            assertSame(failure, result)
        }
    }

    @Test fun `decoding other Redis data and encoding a session do not force logout`() {
        assertFalse(SessionDecodeFailure.matches(RedisException("failed", KryoException("other cache"))))
        assertFalse(SessionDecodeFailure.matches(redisFailure(KryoException("encode"), "save")))
        assertFalse(SessionDecodeFailure.matches(redisFailure(ClassNotFoundException("unrelated"))))
    }

    @Test fun `wrapped and cyclic failures terminate safely`() {
        assertTrue(SessionDecodeFailure.matches(RuntimeException(redisFailure(KryoException("old layout")))))
        val first = RuntimeException()
        val second = RuntimeException(first)
        first.initCause(second)
        assertFalse(SessionDecodeFailure.matches(first))
    }
}
