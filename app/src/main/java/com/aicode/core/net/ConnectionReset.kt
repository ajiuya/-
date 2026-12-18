package com.aicode.core.net

import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

/** Socket errno and HTTP/2 reset messages survive release-build class name obfuscation. */
internal fun IOException.isConnectionReset(): Boolean {
    if (this is EOFException) return true
    val text = message?.lowercase() ?: return false
    return resetMessages.any { it in text }
}

internal enum class TransportFault { RESET, STREAM_CANCEL, CONNECT, TLS_CLOSED }

internal fun IOException.transportFault(): TransportFault? {
    val causes = generateSequence<Throwable>(this) { it.cause }.take(8).toList()
    if (causes.any { it is CertificateException || it is SSLPeerUnverifiedException ||
            it is ProtocolException || it is InterruptedIOException }) return null
    val errors = causes.filterIsInstance<IOException>()
    val reset = errors.any { it.isConnectionReset() }
    if (errors.any { it is SSLException }) {
        if (errors.any { it.message.orEmpty().contains("certificat", ignoreCase = true) }) return null
        return if (reset) TransportFault.TLS_CLOSED else null
    }
    return when {
        errors.any { it.message.equals("stream was reset: CANCEL", ignoreCase = true) } -> TransportFault.STREAM_CANCEL
        errors.any { it is ConnectException } -> TransportFault.CONNECT
        reset -> TransportFault.RESET
        else -> null
    }
}

private val resetMessages = listOf(
    "connection reset",
    "reset by peer",
    "broken pipe",
    "unexpected end of stream",
    "connection closed",
    "socket hang up",
    "econnreset",
    "stream closed",
    "eof",
    "stream was reset: protocol_error",
    "connection abort",
    "econnaborted"
)
