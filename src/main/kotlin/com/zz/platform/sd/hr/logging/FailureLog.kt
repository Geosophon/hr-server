package com.zz.platform.sd.hr.logging

import com.zz.platform.sd.core.exception.ZZException
import org.noear.solon.core.exception.StatusException
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.util.Collections
import java.util.IdentityHashMap

/** Only pass fixed event names and diagnostic IDs/codes, never payloads or credentials. */
object FailureLog {
    private val log = LoggerFactory.getLogger(FailureLog::class.java)
    private val fieldValue = Regex("[A-Za-z0-9_./:{}-]{1,160}")

    fun warn(event: String, failure: Throwable, vararg fields: Pair<String, Any?>) {
        log.warn(description(event, fields), safeCause(failure))
    }

    fun error(event: String, failure: Throwable, vararg fields: Pair<String, Any?>) {
        log.error(description(event, fields), safeCause(failure))
    }

    fun state(event: String, vararg fields: Pair<String, Any?>) {
        log.warn(description(event, fields))
    }

    fun request(event: String, failure: Throwable, vararg fields: Pair<String, Any?>) {
        // Ordinary validation/authentication/conflict responses are expected control flow.
        if (failure is ZZException && failure.code in 400..499) return
        if (failure is StatusException && failure.code in 400..499) return
        error(event, failure, *fields)
    }

    private fun description(event: String, fields: Array<out Pair<String, Any?>>): String =
        event + fields.joinToString("") { (key, value) ->
            val text = value?.toString() ?: "none"
            " $key=" + if (fieldValue.matches(text)) text else "[omitted]"
        }

    /** Preserve locations, types and cause/suppressed chains without arbitrary exception messages.
     * SQL/HTTP/parser messages can contain secrets, resume text or complete provider responses.
     * This copy is also safe to attach to public-facing wrapper exceptions that the platform logs.
     */
    fun safeCause(failure: Throwable): Throwable {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        fun copy(source: Throwable): Throwable {
            if (source is DiagnosticFailure) return source
            if (seen.size >= 32 || !seen.add(source)) return DiagnosticFailure("[exception chain truncated]")
            val details = when (source) {
                is ZZException -> " code=${source.code}"
                is SQLException -> " sqlState=${source.sqlState?.takeIf { Regex("[A-Z0-9]{5}").matches(it) } ?: "unknown"} vendorCode=${source.errorCode}"
                else -> ""
            }
            return DiagnosticFailure(source.javaClass.name + details).apply {
                stackTrace = source.stackTrace.take(64).toTypedArray()
                source.cause?.let { initCause(copy(it)) }
                source.suppressed.take(8).forEach { addSuppressed(copy(it)) }
            }
        }
        return copy(failure)
    }

    private class DiagnosticFailure(private val description: String) : RuntimeException(description) {
        init { stackTrace = emptyArray() }
        override fun toString(): String = description
    }
}
