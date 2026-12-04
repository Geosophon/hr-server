package com.zz.platform.sd.hr.security

import org.redisson.client.RedisException
import java.util.Collections
import java.util.IdentityHashMap

/** An unreadable cached session must require authentication again, never grant access. */
object SessionDecodeFailure {
    fun matches(failure: Throwable): Boolean {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = failure
        var redis = false
        var decode = false
        var sessionRead = false
        while (current != null && seen.size < 32 && seen.add(current)) {
            redis = redis || current is RedisException
            decode = decode || current.javaClass.name == "com.esotericsoftware.kryo.KryoException"
            sessionRead = sessionRead || current.stackTrace.any {
                it.className == "com.zz.platform.sd.auth.tool.SessionToolImpl" && it.methodName == "readSession"
            }
            current = current.cause
        }
        return redis && decode && sessionRead
    }
}
