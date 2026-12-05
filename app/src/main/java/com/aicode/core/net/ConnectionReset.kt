package com.aicode.core.net

import java.io.EOFException
import java.io.IOException

/** Socket errno and HTTP/2 reset messages survive release-build class name obfuscation. */
internal fun IOException.isConnectionReset(): Boolean {
    if (this is EOFException) return true
    val text = message?.lowercase() ?: return false
    return resetMessages.any { it in text }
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
