package com.meshand.app.domain.flightlog

import java.time.Instant

/** Small fixture reader so the offline test suite needs no additional JSON dependency. */
internal class FixtureObject(val fields: Map<String, Any?>) {
    fun text(key: String) = fields[key] as? String
    fun requiredText(key: String) = checkNotNull(text(key)) { "Missing string: $key" }
    fun number(key: String) = fields[key] as? Number
    fun bool(key: String) = fields[key] as? Boolean
    fun obj(key: String) = fields[key] as? FixtureObject
    fun requiredObject(key: String) = checkNotNull(obj(key)) { "Missing object: $key" }
    fun strings(key: String) = (fields[key] as? List<*>)?.map { it as String }.orEmpty()
    fun objects(key: String) = (fields[key] as? List<*>)?.map { it as FixtureObject }.orEmpty()
    fun time(key: String) = text(key)?.let { Instant.parse(it).toEpochMilli() }
    fun at() = checkNotNull(time("at"))
}

internal class FixtureJson(private val source: String) {
    private var cursor = 0

    fun read(): FixtureObject {
        val result = value() as FixtureObject
        whitespace()
        check(cursor == source.length)
        return result
    }

    private fun value(): Any? {
        whitespace()
        return when (source[cursor]) {
            '{' -> objectValue()
            '[' -> arrayValue()
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> number()
        }
    }

    private fun objectValue(): FixtureObject {
        take('{')
        val result = linkedMapOf<String, Any?>()
        if (!take('}')) {
            do {
                val key = string()
                check(take(':') && key !in result)
                result[key] = value()
            } while (take(','))
            check(take('}'))
        }
        return FixtureObject(result)
    }

    private fun arrayValue(): List<Any?> {
        take('[')
        val result = mutableListOf<Any?>()
        if (!take(']')) {
            do result.add(value()) while (take(','))
            check(take(']'))
        }
        return result
    }

    private fun string(): String {
        check(take('"'))
        return buildString {
            while (true) {
                when (val char = source[cursor++]) {
                    '"' -> break
                    '\\' -> append(when (val escape = source[cursor++]) {
                        '"', '\\', '/' -> escape
                        'b' -> '\b'
                        'f' -> '\u000c'
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'u' -> source.substring(cursor, cursor + 4).toInt(16).toChar().also { cursor += 4 }
                        else -> error("Invalid JSON escape")
                    })
                    else -> append(char)
                }
            }
        }
    }

    private fun number(): Number {
        val start = cursor
        while (source.getOrNull(cursor)?.let { it in "-+0123456789.eE" } == true) cursor++
        val token = source.substring(start, cursor)
        return token.toLongOrNull() ?: token.toDouble()
    }

    private fun <T> literal(pattern: String, result: T): T {
        check(source.startsWith(pattern, cursor))
        cursor += pattern.length
        return result
    }

    private fun take(char: Char): Boolean {
        whitespace()
        if (source.getOrNull(cursor) != char) return false
        cursor++
        return true
    }

    private fun whitespace() {
        while (source.getOrNull(cursor)?.isWhitespace() == true) cursor++
    }
}
