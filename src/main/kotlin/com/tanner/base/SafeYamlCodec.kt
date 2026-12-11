package com.tanner.base

import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * Zero-dependency, safe indentation-based YAML 1.2 subset parser and block emitter
 * tailored for Yon DevTools configuration templates (`config/` YAML files) and YPR `product.yaml`.
 *
 * Security guarantees:
 * - Rejects explicit type tags (`!!...` / `!<...>`) to prevent arbitrary object instantiation.
 * - Rejects duplicate keys within the same mapping.
 * - Enforces a strict code-point size limit (`MAX_CODE_POINTS`).
 */
object SafeYamlCodec {

    private const val MAX_CODE_POINTS: Int = 1_000_000

    @JvmStatic
    fun load(input: InputStream): Any? {
        val content = String(input.readAllBytes(), StandardCharsets.UTF_8)
        return load(content)
    }

    @JvmStatic
    fun load(yamlContent: String): Any? {
        if (yamlContent.length > MAX_CODE_POINTS) {
            throw IllegalArgumentException("YAML 内容超出安全大小上限 ($MAX_CODE_POINTS)")
        }
        val cleaned = yamlContent.removePrefix("\uFEFF")
        val rawLines = cleaned.lines()
        val tokens = ArrayList<YamlLine>()

        for ((idx, rawLine) in rawLines.withIndex()) {
            val lineNo = idx + 1
            if (rawLine.indexOf('\t') >= 0 && rawLine.trimStart().isNotEmpty() && rawLine.startsWith("\t")) {
                throw IllegalArgumentException("第 $lineNo 行不允许使用 Tab 缩进")
            }
            val stripped = stripCommentOutsideQuotes(rawLine).trimEnd()
            if (stripped.isBlank()) continue
            val indent = countLeadingSpaces(stripped)
            val content = stripped.substring(indent)
            if (content == "---" || content == "...") continue
            checkNoUnsafeTag(content, lineNo)
            tokens.add(YamlLine(lineNo, indent, content))
        }

        if (tokens.isEmpty()) return null
        val cursor = Cursor(tokens)
        val result = parseNode(cursor, tokens.first().indent)
        if (cursor.hasNext()) {
            val extra = cursor.peek()
            throw IllegalArgumentException("第 ${extra.lineNo} 行存在未预期的缩进或多余内容: ${extra.text}")
        }
        return result
    }

    @JvmStatic
    fun dumpMap(root: Map<String, Any?>): String {
        val sb = StringBuilder()
        writeMap(sb, root, indent = 0)
        return sb.toString()
    }

    private data class YamlLine(
        val lineNo: Int,
        val indent: Int,
        val text: String
    )

    private class Cursor(val lines: List<YamlLine>) {
        var index: Int = 0
        fun hasNext(): Boolean = index < lines.size
        fun peek(): YamlLine = lines[index]
        fun next(): YamlLine = lines[index++]
    }

    private fun parseNode(cursor: Cursor, expectedIndent: Int): Any? {
        val first = cursor.peek()
        return if (isSequenceItem(first.text)) {
            parseSequence(cursor, expectedIndent)
        } else {
            parseMapping(cursor, expectedIndent)
        }
    }

    private fun isSequenceItem(text: String): Boolean =
        text == "-" || text.startsWith("- ")

    private fun parseSequence(cursor: Cursor, seqIndent: Int): List<Any?> {
        val list = ArrayList<Any?>()
        while (cursor.hasNext()) {
            val line = cursor.peek()
            if (line.indent < seqIndent) break
            if (line.indent > seqIndent) {
                throw IllegalArgumentException("第 ${line.lineNo} 行列表缩进不合法")
            }
            if (!isSequenceItem(line.text)) break
            cursor.next()

            val rest = if (line.text == "-") "" else line.text.substring(2).trim()
            if (rest.isEmpty()) {
                if (cursor.hasNext() && cursor.peek().indent > seqIndent) {
                    list.add(parseNode(cursor, cursor.peek().indent))
                } else {
                    list.add(null)
                }
            } else {
                checkNoUnsafeTag(rest, line.lineNo)
                val colonIdx = findKeyValueColon(rest)
                if (colonIdx > 0) {
                    // Inline map start inside sequence item: `- key: value`
                    val itemIndent = seqIndent + 2
                    val map = LinkedHashMap<String, Any?>()
                    val firstKey = unquoteKey(rest.substring(0, colonIdx).trim(), line.lineNo)
                    val firstValRaw = rest.substring(colonIdx + 1).trim()
                    putUnique(map, firstKey, resolveValueOrNested(cursor, itemIndent, firstValRaw, line.lineNo), line.lineNo)

                    while (cursor.hasNext() && cursor.peek().indent >= itemIndent) {
                        val sub = cursor.peek()
                        if (sub.indent > itemIndent) {
                            throw IllegalArgumentException("第 ${sub.lineNo} 行映射缩进不合法")
                        }
                        if (isSequenceItem(sub.text)) break
                        cursor.next()
                        val subColon = findKeyValueColon(sub.text)
                        if (subColon <= 0) {
                            throw IllegalArgumentException("第 ${sub.lineNo} 行缺少键值分隔冒号: ${sub.text}")
                        }
                        val k = unquoteKey(sub.text.substring(0, subColon).trim(), sub.lineNo)
                        val vRaw = sub.text.substring(subColon + 1).trim()
                        putUnique(map, k, resolveValueOrNested(cursor, itemIndent, vRaw, sub.lineNo), sub.lineNo)
                    }
                    list.add(map)
                } else {
                    list.add(resolveFlowOrScalar(cursor, rest, line.lineNo))
                }
            }
        }
        return list
    }

    private fun parseMapping(cursor: Cursor, mapIndent: Int): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        while (cursor.hasNext()) {
            val line = cursor.peek()
            if (line.indent < mapIndent) break
            if (line.indent > mapIndent) {
                throw IllegalArgumentException("第 ${line.lineNo} 行映射缩进不合法: ${line.text}")
            }
            if (isSequenceItem(line.text)) break
            cursor.next()

            val colonIdx = findKeyValueColon(line.text)
            if (colonIdx <= 0) {
                throw IllegalArgumentException("第 ${line.lineNo} 行不是有效的键值对: ${line.text}")
            }
            val key = unquoteKey(line.text.substring(0, colonIdx).trim(), line.lineNo)
            val rawValue = line.text.substring(colonIdx + 1).trim()
            val value = resolveValueOrNested(cursor, mapIndent, rawValue, line.lineNo)
            putUnique(map, key, value, line.lineNo)
        }
        return map
    }

    private fun resolveValueOrNested(
        cursor: Cursor,
        parentIndent: Int,
        rawValue: String,
        lineNo: Int
    ): Any? {
        if (rawValue.isNotEmpty()) {
            return resolveFlowOrScalar(cursor, rawValue, lineNo)
        }
        if (cursor.hasNext()) {
            val next = cursor.peek()
            if (next.indent > parentIndent) {
                return parseNode(cursor, next.indent)
            }
            if (next.indent == parentIndent && isSequenceItem(next.text)) {
                return parseSequence(cursor, next.indent)
            }
        }
        return ""
    }

    private fun resolveFlowOrScalar(cursor: Cursor, rawValue: String, lineNo: Int): Any? {
        checkNoUnsafeTag(rawValue, lineNo)
        val trimmed = rawValue.trim()
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            val sb = StringBuilder(trimmed)
            while (countUnclosedFlowDelimiters(sb) > 0) {
                if (!cursor.hasNext()) {
                    throw IllegalArgumentException("第 $lineNo 行流式集合未闭合: $rawValue")
                }
                val cont = cursor.next()
                checkNoUnsafeTag(cont.text, cont.lineNo)
                sb.append(' ').append(cont.text.trim())
            }
            return parseFlowOrScalar(sb.toString(), lineNo)
        }
        return parseFlowOrScalar(trimmed, lineNo)
    }

    private fun countUnclosedFlowDelimiters(text: CharSequence): Int {
        var inSingle = false
        var inDouble = false
        var depth = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' && inDouble -> i++
                c == '\'' && !inDouble -> inSingle = !inSingle
                c == '"' && !inSingle -> inDouble = !inDouble
                !inSingle && !inDouble -> {
                    if (c == '[' || c == '{') depth++
                    else if (c == ']' || c == '}') depth--
                }
            }
            if (depth < 0) {
                throw IllegalArgumentException("YAML 流式集合括号不匹配: $text")
            }
            i++
        }
        return depth
    }

    private fun putUnique(map: MutableMap<String, Any?>, key: String, value: Any?, lineNo: Int) {
        if (map.containsKey(key)) {
            throw IllegalArgumentException("第 $lineNo 行检测到重复的 YAML 键: $key")
        }
        map[key] = value
    }

    private fun parseFlowOrScalar(raw: String, lineNo: Int): Any? {
        val trimmed = raw.trim()
        if (trimmed == "[]") return emptyList<Any?>()
        if (trimmed == "{}") return LinkedHashMap<String, Any?>()
        if (trimmed.startsWith("[") && trimmed.endsWith("]") && closesAtEnd(trimmed, '[', ']')) {
            val inner = trimmed.substring(1, trimmed.length - 1).trim()
            if (inner.isEmpty()) return emptyList<Any?>()
            val items = splitFlowItems(inner).map { it.trim() }.filter { it.isNotEmpty() }
            return items.map { parseFlowOrScalar(it, lineNo) }
        }
        if (trimmed.startsWith("{") && trimmed.endsWith("}") && closesAtEnd(trimmed, '{', '}')) {
            val inner = trimmed.substring(1, trimmed.length - 1).trim()
            if (inner.isEmpty()) return LinkedHashMap<String, Any?>()
            val out = LinkedHashMap<String, Any?>()
            for (rawEntry in splitFlowItems(inner)) {
                val entry = rawEntry.trim()
                if (entry.isEmpty()) continue
                val idx = findKeyValueColon(entry)
                if (idx <= 0) throw IllegalArgumentException("第 $lineNo 行内联映射语法错误: $trimmed")
                val k = unquoteKey(entry.substring(0, idx).trim(), lineNo)
                val v = parseFlowOrScalar(entry.substring(idx + 1).trim(), lineNo)
                putUnique(out, k, v, lineNo)
            }
            return out
        }
        return parseScalar(trimmed, lineNo)
    }

    private fun closesAtEnd(text: String, openChar: Char, closeChar: Char): Boolean {
        var inSingle = false
        var inDouble = false
        var depth = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' && inDouble -> i++
                c == '\'' && !inDouble -> inSingle = !inSingle
                c == '"' && !inSingle -> inDouble = !inDouble
                !inSingle && !inDouble -> {
                    if (c == openChar) depth++
                    else if (c == closeChar) {
                        depth--
                        if (depth == 0) {
                            return i == text.length - 1
                        }
                    }
                }
            }
            i++
        }
        return false
    }

    private fun splitFlowItems(inner: String): List<String> {
        val result = ArrayList<String>()
        var inSingle = false
        var inDouble = false
        var depth = 0
        var start = 0
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            when {
                c == '\\' && inDouble -> i++
                c == '\'' && !inDouble -> inSingle = !inSingle
                c == '"' && !inSingle -> inDouble = !inDouble
                !inSingle && !inDouble -> {
                    if (c == '[' || c == '{') depth++
                    else if (c == ']' || c == '}') depth--
                    else if (c == ',' && depth == 0) {
                        result.add(inner.substring(start, i))
                        start = i + 1
                    }
                }
            }
            i++
        }
        result.add(inner.substring(start))
        return result
    }

    private fun parseScalar(raw: String, lineNo: Int): Any? {
        checkNoUnsafeTag(raw, lineNo)
        if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) {
            return unescapeDoubleQuoted(raw.substring(1, raw.length - 1))
        }
        if (raw.startsWith("'") && raw.endsWith("'") && raw.length >= 2) {
            return raw.substring(1, raw.length - 1).replace("''", "'")
        }
        return when (raw) {
            "null", "Null", "NULL", "~" -> null
            "true", "True", "TRUE" -> true
            "false", "False", "FALSE" -> false
            else -> {
                if (raw.matches(Regex("-?(0|[1-9]\\d*)"))) {
                    raw.toIntOrNull() ?: raw.toLongOrNull() ?: raw
                } else {
                    raw
                }
            }
        }
    }

    private fun unquoteKey(rawKey: String, lineNo: Int): String {
        val parsed = parseScalar(rawKey, lineNo)?.toString().orEmpty()
        if (parsed.isEmpty()) {
            throw IllegalArgumentException("第 $lineNo 行 YAML 键名不能为空")
        }
        return parsed
    }

    private fun unescapeDoubleQuoted(inner: String): String {
        val sb = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            if (c == '\\' && i + 1 < inner.length) {
                val next = inner[++i]
                when (next) {
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'u' -> {
                        if (i + 4 < inner.length) {
                            val hex = inner.substring(i + 1, i + 5)
                            sb.append(hex.toInt(16).toChar())
                            i += 4
                        } else {
                            sb.append("\\u")
                        }
                    }
                    else -> sb.append(next)
                }
            } else {
                sb.append(c)
            }
            i++
        }
        return sb.toString()
    }

    private fun findKeyValueColon(text: String): Int {
        var inSingle = false
        var inDouble = false
        var flowDepth = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' && inDouble -> i++
                c == '\'' && !inDouble -> inSingle = !inSingle
                c == '"' && !inSingle -> inDouble = !inDouble
                !inSingle && !inDouble -> {
                    when (c) {
                        '[', '{' -> flowDepth++
                        ']', '}' -> if (flowDepth > 0) flowDepth--
                        ':' -> {
                            if (flowDepth == 0 && (i + 1 == text.length || text[i + 1] == ' ')) {
                                return i
                            }
                        }
                    }
                }
            }
            i++
        }
        return -1
    }

    private fun stripCommentOutsideQuotes(line: String): String {
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '\\' && inDouble -> i++
                c == '\'' && !inDouble -> inSingle = !inSingle
                c == '"' && !inSingle -> inDouble = !inDouble
                c == '#' && !inSingle && !inDouble -> {
                    if (i == 0 || line[i - 1].isWhitespace()) {
                        return line.substring(0, i)
                    }
                }
            }
            i++
        }
        return line
    }

    private fun countLeadingSpaces(text: String): Int {
        var count = 0
        while (count < text.length && text[count] == ' ') count++
        return count
    }

    private fun checkNoUnsafeTag(text: String, lineNo: Int) {
        val trimmed = text.trimStart()
        if (trimmed.startsWith("!") || trimmed.contains(" !!")) {
            throw IllegalArgumentException("第 $lineNo 行包含不允许的 YAML 类型标签: $trimmed")
        }
    }

    // ---- Block YAML Emitter ----

    @Suppress("UNCHECKED_CAST")
    private fun writeMap(sb: StringBuilder, map: Map<String, Any?>, indent: Int) {
        val pad = " ".repeat(indent)
        for ((key, value) in map) {
            val formattedKey = formatKey(key)
            when (value) {
                null -> sb.append(pad).append(formattedKey).appendLine(": null")
                is Map<*, *> -> {
                    if (value.isEmpty()) {
                        sb.append(pad).append(formattedKey).appendLine(": {}")
                    } else {
                        sb.append(pad).append(formattedKey).appendLine(":")
                        writeMap(sb, value as Map<String, Any?>, indent + 2)
                    }
                }
                is Iterable<*> -> {
                    val items = value.toList()
                    if (items.isEmpty()) {
                        sb.append(pad).append(formattedKey).appendLine(": []")
                    } else {
                        sb.append(pad).append(formattedKey).appendLine(":")
                        writeList(sb, items, indent)
                    }
                }
                is Boolean, is Number -> {
                    sb.append(pad).append(formattedKey).append(": ").appendLine(value.toString())
                }
                else -> {
                    sb.append(pad).append(formattedKey).append(": ").appendLine(formatStringScalar(value.toString()))
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun writeList(sb: StringBuilder, items: List<Any?>, indent: Int) {
        val pad = " ".repeat(indent)
        for (item in items) {
            when (item) {
                is Map<*, *> -> {
                    if (item.isEmpty()) {
                        sb.append(pad).appendLine("- {}")
                    } else {
                        val entries = (item as Map<String, Any?>).entries.toList()
                        val first = entries.first()
                        writeFirstSequenceMapEntry(sb, pad, first.key, first.value, indent + 2)
                        if (entries.size > 1) {
                            val rest = LinkedHashMap<String, Any?>()
                            for (idx in 1 until entries.size) {
                                rest[entries[idx].key] = entries[idx].value
                            }
                            writeMap(sb, rest, indent + 2)
                        }
                    }
                }
                null -> sb.append(pad).appendLine("- null")
                is Boolean, is Number -> sb.append(pad).append("- ").appendLine(item.toString())
                else -> sb.append(pad).append("- ").appendLine(formatStringScalar(item.toString()))
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun writeFirstSequenceMapEntry(
        sb: StringBuilder,
        seqPad: String,
        key: String,
        value: Any?,
        childIndent: Int
    ) {
        val fk = formatKey(key)
        when (value) {
            null -> sb.append(seqPad).append("- ").append(fk).appendLine(": null")
            is Map<*, *> -> {
                if (value.isEmpty()) {
                    sb.append(seqPad).append("- ").append(fk).appendLine(": {}")
                } else {
                    sb.append(seqPad).append("- ").append(fk).appendLine(":")
                    writeMap(sb, value as Map<String, Any?>, childIndent + 2)
                }
            }
            is Iterable<*> -> {
                val items = value.toList()
                if (items.isEmpty()) {
                    sb.append(seqPad).append("- ").append(fk).appendLine(": []")
                } else {
                    sb.append(seqPad).append("- ").append(fk).appendLine(":")
                    writeList(sb, items, childIndent)
                }
            }
            is Boolean, is Number -> sb.append(seqPad).append("- ").append(fk).append(": ").appendLine(value.toString())
            else -> sb.append(seqPad).append("- ").append(fk).append(": ").appendLine(formatStringScalar(value.toString()))
        }
    }

    private fun formatKey(key: String): String {
        return if (key.matches(Regex("[a-zA-Z0-9._-]+"))) key else quoteDouble(key)
    }

    private fun formatStringScalar(str: String): String {
        if (str.isEmpty()) return "''"
        val lower = str.lowercase()
        val needsQuoting = lower in setOf("null", "~", "true", "false", "yes", "no", "on", "off") ||
            str.matches(Regex("-?(0|[1-9]\\d*)(\\.\\d+)?")) ||
            str.first() in charArrayOf(' ', '\t', '-', '?', ':', '[', ']', '{', '}', '#', '&', '*', '!', '|', '>', '\'', '"', '%', '@', '`') ||
            str.last() == ' ' ||
            str.contains(": ") ||
            str.contains(" #") ||
            str.contains('\n') ||
            str.contains('\r')
        return if (needsQuoting) quoteDouble(str) else str
    }

    private fun quoteDouble(str: String): String {
        val sb = StringBuilder(str.length + 4)
        sb.append('"')
        for (c in str) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
