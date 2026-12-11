package maya.data.json

import java.util.Locale

private const val UNICODE_HEX_LENGTH = 4
private const val HEX_RADIX = 16

/**
 * Compact pure-Kotlin RFC 8259 JSON parser and serializer so wire contracts and Google RPC error
 * envelopes execute identically in JVM unit tests and on Android hardware.
 */
object MinimalJson {

    private const val CONTROL_CHAR_LIMIT = 0x20

    /**
     * Parses [input] into a [JsonVal] tree, returning `null` when [input] is blank or malformed.
     *
     * Verified by:
     * - HttpSpatialEdgeClientTest.`routes AQ enterprise key to Vertex AI Express with x-goog-api-key header`
     * - HttpSpatialEdgeClientTest.`surfaces HTTP 403 PERMISSION_DENIED and Google reason without leaking AQ key`
     */
    fun parse(input: String?): JsonVal? {
        val result = if (input.isNullOrBlank()) {
            null
        } else {
            val cursor = JsonCursor(input)
            val value = cursor.readValue()
            cursor.skipWhitespace()
            if (cursor.isAtEnd) value else null
        }
        return result
    }

    /**
     * Serializes [value] into compact UTF-8 JSON text with RFC 8259 string escaping.
     *
     * Verified by:
     * - HttpSpatialEdgeClientTest.`routes AQ enterprise key to Vertex AI Express with x-goog-api-key header`
     * - HttpSpatialEdgeClientTest.`routes to maya-spatial-edge proxy when explicit base URL is configured`
     */
    fun stringify(value: JsonVal): String {
        val sb = StringBuilder()
        appendValue(sb, value)
        return sb.toString()
    }

    private fun appendValue(sb: StringBuilder, value: JsonVal) {
        when (value) {
            is JsonVal.Obj -> {
                sb.append('{')
                var first = true
                for ((k, v) in value.entries) {
                    if (!first) sb.append(',')
                    first = false
                    appendEscapedString(sb, k)
                    sb.append(':')
                    appendValue(sb, v)
                }
                sb.append('}')
            }
            is JsonVal.Arr -> {
                sb.append('[')
                value.items.forEachIndexed { index, item ->
                    if (index > 0) sb.append(',')
                    appendValue(sb, item)
                }
                sb.append(']')
            }
            is JsonVal.Str -> appendEscapedString(sb, value.value)
            is JsonVal.Num -> sb.append(value.raw)
            is JsonVal.Bool -> sb.append(value.value)
            JsonVal.Null -> sb.append("null")
        }
    }

    private fun appendEscapedString(sb: StringBuilder, text: String) {
        sb.append('"')
        for (ch in text) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < CONTROL_CHAR_LIMIT) {
                    sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }
}

private class JsonCursor(private val src: String) {
    private var pos: Int = 0

    val isAtEnd: Boolean
        get() = pos >= src.length

    fun skipWhitespace() {
        while (pos < src.length && isJsonWhitespace(src[pos])) {
            pos++
        }
    }

    fun readValue(): JsonVal? {
        skipWhitespace()
        return if (pos >= src.length) {
            null
        } else {
            when (src[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()?.let(JsonVal::Str)
                't' -> readLiteral("true", JsonVal.Bool(true))
                'f' -> readLiteral("false", JsonVal.Bool(false))
                'n' -> readLiteral("null", JsonVal.Null)
                else -> readNumber()
            }
        }
    }

    private fun readObject(): JsonVal.Obj? {
        pos++
        skipWhitespace()
        if (pos < src.length && src[pos] == '}') {
            pos++
            return JsonVal.Obj(emptyMap())
        }

        val map = LinkedHashMap<String, JsonVal>()
        var separator = ','
        var ok = true
        while (separator == ',' && ok) {
            val member = readSingleMember()
            if (member == null) {
                ok = false
            } else {
                map[member.first] = member.second
                skipWhitespace()
                separator = if (pos < src.length) src[pos++] else '\u0000'
            }
        }
        return if (ok && separator == '}') JsonVal.Obj(map) else null
    }

    private fun readSingleMember(): Pair<String, JsonVal>? {
        skipWhitespace()
        val key = if (pos < src.length && src[pos] == '"') readString() else null
        skipWhitespace()
        val hasColon = key != null && pos < src.length && src[pos] == ':'
        if (hasColon) pos++
        val value = if (hasColon) readValue() else null
        return if (key != null && value != null) key to value else null
    }

    private fun readArray(): JsonVal.Arr? {
        pos++
        skipWhitespace()
        if (pos < src.length && src[pos] == ']') {
            pos++
            return JsonVal.Arr(emptyList())
        }

        val items = mutableListOf<JsonVal>()
        var separator = ','
        var ok = true
        while (separator == ',' && ok) {
            val item = readValue()
            if (item == null) {
                ok = false
            } else {
                items += item
                skipWhitespace()
                separator = if (pos < src.length) src[pos++] else '\u0000'
            }
        }
        return if (ok && separator == ']') JsonVal.Arr(items) else null
    }

    private fun readString(): String? {
        pos++
        val sb = StringBuilder()
        var closed = false
        var failed = false
        while (pos < src.length && !closed && !failed) {
            val ch = src[pos++]
            when (ch) {
                '"' -> closed = true
                '\\' -> {
                    val unescaped = readEscapeSequence()
                    if (unescaped == null) failed = true else sb.append(unescaped)
                }
                else -> sb.append(ch)
            }
        }
        return if (closed) sb.toString() else null
    }

    private fun readEscapeSequence(): Char? = if (pos >= src.length) {
        null
    } else {
        when (val esc = src[pos++]) {
            '"', '\\', '/' -> esc
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> {
                val end = pos + UNICODE_HEX_LENGTH
                val ch = if (end <= src.length) src.substring(pos, end).toIntOrNull(HEX_RADIX)?.toChar() else null
                if (ch != null) pos = end
                ch
            }
            else -> null
        }
    }

    private fun readLiteral(expected: String, result: JsonVal): JsonVal? {
        val matches = src.regionMatches(pos, expected, 0, expected.length)
        if (matches) pos += expected.length
        return if (matches) result else null
    }

    private fun readNumber(): JsonVal.Num? {
        val start = pos
        while (pos < src.length && isJsonNumberChar(src[pos])) {
            pos++
        }
        val token = src.substring(start, pos)
        return if (token.isNotEmpty() && token.toDoubleOrNull() != null) {
            JsonVal.Num(token)
        } else {
            null
        }
    }
}

private fun isJsonWhitespace(ch: Char): Boolean =
    ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t'

private fun isJsonNumberChar(ch: Char): Boolean =
    ch in '0'..'9' || ch == '-' || ch == '+' || ch == '.' || ch == 'e' || ch == 'E'
