package com.stardive.android.actionmodels

/**
 * Splits a server-sent-events byte stream into `data:` payloads. Ported from
 * `Core/ActionModels/Sources/ActionModels/ServerSentEventDecoder.swift`.
 *
 * Chat-completions endpoints put each chunk on a single `data:` line, so every data line is one
 * payload. Blank lines, comments (": ping") and other fields are skipped. Lines end at "\n",
 * "\r\n" or "\r", and a line is decoded as UTF-8 only once complete, so a character split across
 * network reads arrives whole. As the SSE standard requires, an unterminated line at the end of
 * the stream is discarded: it may have been cut off.
 */
class ServerSentEventDecoder {
    private val line = java.io.ByteArrayOutputStream()
    private var afterCarriageReturn = false

    /** Adds one byte and returns the payload of the data line it completes, if any. */
    fun push(byte: Byte): String? {
        val wasAfterCarriageReturn = afterCarriageReturn
        afterCarriageReturn = byte == 0x0D.toByte()
        val value = byte.toInt() and 0xFF
        return when {
            value == 0x0A && wasAfterCarriageReturn -> null
            value == 0x0A || value == 0x0D -> endLine()
            else -> {
                line.write(value)
                null
            }
        }
    }

    private fun endLine(): String? {
        val bytes = line.toByteArray()
        line.reset()
        if (!startsWithDataField(bytes)) return null
        var start = dataField.size
        if (start < bytes.size && bytes[start] == 0x20.toByte()) start++
        return String(bytes, start, bytes.size - start, Charsets.UTF_8)
    }

    private fun startsWithDataField(bytes: ByteArray): Boolean {
        if (bytes.size < dataField.size) return false
        for (index in dataField.indices) if (bytes[index] != dataField[index]) return false
        return true
    }

    private companion object {
        val dataField = "data:".toByteArray(Charsets.UTF_8)
    }
}
