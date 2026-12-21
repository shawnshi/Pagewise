package io.pagewise.reader

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Pure JVM bounded PDF Info dictionary & XMP metadata parser.
 * Avoids bundling native Pdfium (~4.94 MB) when only title/author are needed;
 * cover rendering already uses Android's platform PdfRenderer.
 */
internal object NativePdfInfoParser {
    private const val HEADER_SCAN_BYTES = 1024
    private const val TAIL_TRAILER_BYTES = 64 * 1024
    private const val FALLBACK_HEAD_BYTES = 128 * 1024
    private const val FALLBACK_TAIL_BYTES = 256 * 1024
    private const val XMP_SCAN_BYTES = 256 * 1024
    private const val XREF_MAX_BYTES = 512 * 1024
    private const val OBJ_MAX_BYTES = 32 * 1024
    private const val MAX_PREV_HOPS = 4
    private const val MAX_STRING_BYTES = 4096
    private const val MAX_META_CHARS = 512

    private val LATIN1: Charset = StandardCharsets.ISO_8859_1
    private val UTF8: Charset = StandardCharsets.UTF_8
    private val UTF16BE: Charset = StandardCharsets.UTF_16BE
    private val STARTXREF_REGEX = Regex("""startxref\s+(\d+)""")
    private val INFO_REF_REGEX = Regex("""/Info\s+(\d+)\s+(\d+)\s+R\b""")
    private val PREV_REGEX = Regex("""/Prev\s+(\d+)\b""")
    private val WS_REGEX = Regex("""\s+""")

    fun parseMetadata(
        file: File,
        fallbackTitle: String,
    ): Pair<String, String> {
        val safeFallback = cleanText(fallbackTitle)
        val length = runCatching { if (file.isFile) file.length() else 0L }.getOrDefault(0L)
        if (length <= 0L) return safeFallback to ""

        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (!hasPdfHeader(raf, length)) return safeFallback to ""

                var title = ""
                var author = ""

                val tailStart = (length - TAIL_TRAILER_BYTES).coerceAtLeast(0L)
                val tailText = readAsciiRange(raf, tailStart, (length - tailStart).toInt())
                val startXref = STARTXREF_REGEX.findAll(tailText).lastOrNull()?.groupValues?.get(1)?.toLongOrNull()

                val xrefOffsets = mutableListOf<Long>()
                var infoRef = findInfoRefInTrailer(tailText)
                var cursor = startXref
                var hops = 0
                val visited = mutableSetOf<Long>()
                while (cursor != null && cursor in 0L until length && hops < MAX_PREV_HOPS && visited.add(cursor)) {
                    xrefOffsets.add(cursor)
                    val chunkLen = (length - cursor).coerceAtMost(XREF_MAX_BYTES.toLong()).toInt()
                    val chunk = readAsciiRange(raf, cursor, chunkLen)
                    if (infoRef == null) {
                        infoRef = findInfoRefNearXref(chunk)
                    }
                    cursor = findPrevOffset(chunk)
                    hops++
                }

                if (infoRef != null) {
                    val (objNum, genNum) = infoRef
                    val objBytes =
                        locateObjectByXref(raf, length, xrefOffsets, objNum, genNum)
                            ?: locateObjectByBoundedScan(raf, length, objNum, genNum)
                    if (objBytes != null) {
                        val (parsedTitle, parsedAuthor) = parseInfoDictionary(objBytes)
                        if (parsedTitle.isNotEmpty()) title = parsedTitle
                        if (parsedAuthor.isNotEmpty()) author = parsedAuthor
                    }
                }

                if (title.isEmpty() || author.isEmpty()) {
                    val xmp = scanXmp(raf, length)
                    if (xmp != null) {
                        if (title.isEmpty()) title = xmp.first
                        if (author.isEmpty()) author = xmp.second
                    }
                }

                title.ifEmpty { safeFallback } to author
            }
        } catch (_: Exception) {
            safeFallback to ""
        }
    }

    private fun hasPdfHeader(
        raf: RandomAccessFile,
        length: Long,
    ): Boolean {
        val len = length.coerceAtMost(HEADER_SCAN_BYTES.toLong()).toInt()
        val head = readBytesRange(raf, 0L, len)
        val needle = byteArrayOf('%'.code.toByte(), 'P'.code.toByte(), 'D'.code.toByte(), 'F'.code.toByte(), '-'.code.toByte())
        return indexOfBytes(head, needle, 0) >= 0
    }

    private fun findInfoRefInTrailer(tail: String): Pair<Int, Int>? {
        val trailerIdx = tail.lastIndexOf("trailer")
        val search = if (trailerIdx >= 0) tail.substring(trailerIdx) else tail
        val match = INFO_REF_REGEX.findAll(search).lastOrNull() ?: return null
        val obj = match.groupValues[1].toIntOrNull() ?: return null
        val gen = match.groupValues[2].toIntOrNull() ?: return null
        return obj to gen
    }

    private fun findInfoRefNearXref(chunk: String): Pair<Int, Int>? {
        val dictSlice =
            chunk.indexOf("stream").let { streamIdx ->
                val trailerIdx = chunk.indexOf("trailer")
                when {
                    trailerIdx >= 0 -> chunk.substring(trailerIdx)
                    streamIdx > 0 -> chunk.substring(0, streamIdx)
                    else -> chunk.take(16 * 1024)
                }
            }
        val match = INFO_REF_REGEX.find(dictSlice) ?: return null
        val obj = match.groupValues[1].toIntOrNull() ?: return null
        val gen = match.groupValues[2].toIntOrNull() ?: return null
        return obj to gen
    }

    private fun findPrevOffset(chunk: String): Long? {
        val dictSlice =
            chunk.indexOf("stream").let { streamIdx ->
                val trailerIdx = chunk.indexOf("trailer")
                when {
                    trailerIdx >= 0 -> chunk.substring(trailerIdx)
                    streamIdx > 0 -> chunk.substring(0, streamIdx)
                    else -> chunk.take(16 * 1024)
                }
            }
        return PREV_REGEX.find(dictSlice)?.groupValues?.get(1)?.toLongOrNull()
    }

    private fun locateObjectByXref(
        raf: RandomAccessFile,
        length: Long,
        xrefOffsets: List<Long>,
        targetObj: Int,
        targetGen: Int,
    ): ByteArray? {
        for (xrefPos in xrefOffsets) {
            val chunkLen = (length - xrefPos).coerceAtMost(XREF_MAX_BYTES.toLong()).toInt()
            val text = readAsciiRange(raf, xrefPos, chunkLen)
            val offset = parseClassicXrefOffset(text, targetObj, targetGen) ?: continue
            if (offset in 0L until length) {
                val raw = readBytesRange(raf, offset, (length - offset).coerceAtMost(OBJ_MAX_BYTES.toLong()).toInt())
                extractObjectDictionary(raw, targetObj, targetGen)?.let { return it }
            }
        }
        return null
    }

    private fun parseClassicXrefOffset(
        text: String,
        targetObj: Int,
        targetGen: Int,
    ): Long? {
        val trimmedStart = text.indexOfFirst { !it.isWhitespace() }
        if (trimmedStart < 0 || !text.startsWith("xref", trimmedStart)) return null
        var pos = trimmedStart + 4
        val limit = text.length
        while (pos < limit) {
            while (pos < limit && text[pos].isWhitespace()) pos++
            if (pos >= limit || text.startsWith("trailer", pos)) break
            val lineEnd = findLineEnd(text, pos)
            val header = text.substring(pos, lineEnd).trim().split(WS_REGEX)
            pos = skipLineEnd(text, lineEnd)
            if (header.size != 2) break
            val startObj = header[0].toIntOrNull() ?: break
            val count = header[1].toIntOrNull() ?: break
            if (startObj < 0 || count < 0 || count > 200_000) break
            val startObjLong = startObj.toLong()
            val endObjLong = startObjLong + count.toLong()
            if (targetObj.toLong() in startObjLong until endObjLong) {
                val rel = (targetObj.toLong() - startObjLong).toInt()
                var entryPos = pos
                var idx = 0
                while (idx < count && entryPos < limit) {
                    val eEnd = findLineEnd(text, entryPos)
                    if (idx == rel) {
                        val parts = text.substring(entryPos, eEnd).trim().split(WS_REGEX)
                        if (parts.size >= 3 && parts[2] == "n") {
                            val gen = parts[1].toIntOrNull()
                            if (gen == targetGen) {
                                return parts[0].toLongOrNull()
                            }
                        }
                        return null
                    }
                    entryPos = skipLineEnd(text, eEnd)
                    idx++
                }
                return null
            } else {
                var skipped = 0
                while (skipped < count && pos < limit) {
                    val eEnd = findLineEnd(text, pos)
                    pos = skipLineEnd(text, eEnd)
                    skipped++
                }
            }
        }
        return null
    }

    private fun locateObjectByBoundedScan(
        raf: RandomAccessFile,
        length: Long,
        targetObj: Int,
        targetGen: Int,
    ): ByteArray? {
        val marker = "$targetObj $targetGen obj".toByteArray(LATIN1)
        val tailStart = (length - FALLBACK_TAIL_BYTES).coerceAtLeast(0L)
        val tailBytes = readBytesRange(raf, tailStart, (length - tailStart).toInt())
        findObjectDictInBuffer(tailBytes, marker)?.let { return it }

        val headLen = length.coerceAtMost(FALLBACK_HEAD_BYTES.toLong()).toInt()
        val headBytes = readBytesRange(raf, 0L, headLen)
        return findObjectDictInBuffer(headBytes, marker)
    }

    private fun findObjectDictInBuffer(
        buffer: ByteArray,
        marker: ByteArray,
    ): ByteArray? {
        var searchFrom = 0
        while (searchFrom < buffer.size) {
            val hit = indexOfBytes(buffer, marker, searchFrom)
            if (hit < 0) return null
            val beforeOk = hit == 0 || isPdfDelimiterOrWs(buffer[hit - 1])
            val afterIdx = hit + marker.size
            val afterOk = afterIdx < buffer.size && isPdfDelimiterOrWs(buffer[afterIdx])
            if (beforeOk && afterOk) {
                val sliceEnd = (hit + OBJ_MAX_BYTES).coerceAtMost(buffer.size)
                val dict = extractDictionaryAfter(buffer, afterIdx, sliceEnd)
                if (dict != null) return dict
            }
            searchFrom = hit + marker.size
        }
        return null
    }

    private fun extractObjectDictionary(
        raw: ByteArray,
        targetObj: Int,
        targetGen: Int,
    ): ByteArray? {
        val marker = "$targetObj $targetGen obj".toByteArray(LATIN1)
        var searchFrom = 0
        while (searchFrom < raw.size) {
            val hit = indexOfBytes(raw, marker, searchFrom)
            if (hit < 0) return null
            val beforeOk = hit == 0 || isPdfDelimiterOrWs(raw[hit - 1])
            val afterIdx = hit + marker.size
            val afterOk = afterIdx < raw.size && isPdfDelimiterOrWs(raw[afterIdx])
            if (beforeOk && afterOk) {
                return extractDictionaryAfter(raw, afterIdx, raw.size)
            }
            searchFrom = hit + marker.size
        }
        return null
    }

    private fun extractDictionaryAfter(
        buffer: ByteArray,
        start: Int,
        limit: Int,
    ): ByteArray? {
        var i = skipWsAndComments(buffer, start, limit)
        if (i + 1 >= limit || buffer[i] != '<'.code.toByte() || buffer[i + 1] != '<'.code.toByte()) return null
        val dictStart = i
        var depth = 0
        while (i < limit) {
            val b = buffer[i]
            if (b == '('.code.toByte()) {
                i = skipLiteralString(buffer, i, limit)
                continue
            }
            if (b == '<'.code.toByte()) {
                if (i + 1 < limit && buffer[i + 1] == '<'.code.toByte()) {
                    depth++
                    i += 2
                    continue
                }
                i = skipHexString(buffer, i, limit)
                continue
            }
            if (b == '>'.code.toByte() && i + 1 < limit && buffer[i + 1] == '>'.code.toByte()) {
                depth--
                i += 2
                if (depth == 0) {
                    return buffer.copyOfRange(dictStart, i)
                }
                continue
            }
            if (b == '%'.code.toByte()) {
                while (i < limit && buffer[i] != '\n'.code.toByte() && buffer[i] != '\r'.code.toByte()) i++
                continue
            }
            i++
        }
        return null
    }

    private fun parseInfoDictionary(dict: ByteArray): Pair<String, String> {
        var title = ""
        var author = ""
        var i = 0
        var depth = 0
        val limit = dict.size
        while (i < limit) {
            val b = dict[i]
            if (b == '%'.code.toByte()) {
                while (i < limit && dict[i] != '\n'.code.toByte() && dict[i] != '\r'.code.toByte()) i++
                continue
            }
            if (b == '<'.code.toByte()) {
                if (i + 1 < limit && dict[i + 1] == '<'.code.toByte()) {
                    depth++
                    i += 2
                    continue
                }
                i = skipHexString(dict, i, limit)
                continue
            }
            if (b == '>'.code.toByte() && i + 1 < limit && dict[i + 1] == '>'.code.toByte()) {
                depth = (depth - 1).coerceAtLeast(0)
                i += 2
                if (depth == 0) break
                continue
            }
            if (b == '/'.code.toByte() && depth == 1) {
                val nameStart = i + 1
                var nameEnd = nameStart
                while (nameEnd < limit && !isPdfDelimiterOrWs(dict[nameEnd])) nameEnd++
                val key = String(dict, nameStart, nameEnd - nameStart, LATIN1)
                if (key == "Title" || key == "Author") {
                    val valStart = skipWsAndComments(dict, nameEnd, limit)
                    val parsed =
                        when {
                            valStart >= limit -> null
                            dict[valStart] == '('.code.toByte() -> parseLiteralString(dict, valStart, limit)
                            dict[valStart] == '<'.code.toByte() && (valStart + 1 >= limit || dict[valStart + 1] != '<'.code.toByte()) ->
                                parseHexString(dict, valStart, limit)
                            else -> null
                        }
                    if (parsed != null) {
                        val cleaned = cleanText(parsed.first)
                        if (key == "Title" && title.isEmpty()) title = cleaned
                        if (key == "Author" && author.isEmpty()) author = cleaned
                        i = parsed.second
                        continue
                    }
                }
                i = nameEnd
                continue
            }
            if (b == '('.code.toByte()) {
                i = skipLiteralString(dict, i, limit)
                continue
            }
            i++
        }
        return title to author
    }

    private fun parseLiteralString(
        buffer: ByteArray,
        start: Int,
        limit: Int,
    ): Pair<String, Int>? {
        if (start >= limit || buffer[start] != '('.code.toByte()) return null
        val out = ByteArrayOutputStream()
        var i = start + 1
        var depth = 1
        while (i < limit && depth > 0) {
            val b = buffer[i].toInt() and 0xFF
            when (b) {
                '\\'.code -> {
                    i++
                    if (i >= limit) break
                    when (val esc = buffer[i].toInt() and 0xFF) {
                        'n'.code -> out.write('\n'.code)
                        'r'.code -> out.write('\r'.code)
                        't'.code -> out.write('\t'.code)
                        'b'.code -> out.write('\b'.code)
                        'f'.code -> out.write(0x0C)
                        '('.code, ')'.code, '\\'.code -> out.write(esc)
                        '\r'.code -> {
                            if (i + 1 < limit && buffer[i + 1] == '\n'.code.toByte()) i++
                        }
                        '\n'.code -> Unit
                        in '0'.code..'7'.code -> {
                            var oct = esc - '0'.code
                            var count = 1
                            while (count < 3 && i + 1 < limit) {
                                val next = buffer[i + 1].toInt() and 0xFF
                                if (next in '0'.code..'7'.code) {
                                    oct = (oct shl 3) + (next - '0'.code)
                                    i++
                                    count++
                                } else {
                                    break
                                }
                            }
                            out.write(oct and 0xFF)
                        }
                        else -> out.write(esc)
                    }
                    i++
                }
                '('.code -> {
                    depth++
                    out.write(b)
                    i++
                }
                ')'.code -> {
                    depth--
                    if (depth > 0) out.write(b)
                    i++
                }
                '\r'.code -> {
                    out.write('\n'.code)
                    if (i + 1 < limit && buffer[i + 1] == '\n'.code.toByte()) i++
                    i++
                }
                else -> {
                    out.write(b)
                    i++
                }
            }
            if (out.size() > MAX_STRING_BYTES) {
                i = skipLiteralString(buffer, i, limit, initialDepth = depth)
                break
            }
        }
        return decodePdfBytes(out.toByteArray()) to i
    }

    private fun parseHexString(
        buffer: ByteArray,
        start: Int,
        limit: Int,
    ): Pair<String, Int>? {
        if (start >= limit || buffer[start] != '<'.code.toByte()) return null
        val hex = StringBuilder()
        var i = start + 1
        while (i < limit) {
            val c = (buffer[i].toInt() and 0xFF).toChar()
            i++
            if (c == '>') break
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C' || c == '\u0000') continue
            if (hex.length < MAX_STRING_BYTES * 2) hex.append(c)
        }
        if (hex.length % 2 == 1) hex.append('0')
        val out = ByteArray(hex.length / 2)
        for (idx in out.indices) {
            val hi = hexDigit(hex[idx * 2])
            val lo = hexDigit(hex[idx * 2 + 1])
            if (hi < 0 || lo < 0) return "" to i
            out[idx] = ((hi shl 4) or lo).toByte()
        }
        return decodePdfBytes(out) to i
    }

    private fun decodePdfBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        return when {
            bytes.size >= 2 && (bytes[0].toInt() and 0xFF) == 0xFE && (bytes[1].toInt() and 0xFF) == 0xFF -> {
                val evenLen = (bytes.size - 2) and 1.inv()
                if (evenLen <= 0) "" else String(bytes, 2, evenLen, UTF16BE)
            }
            bytes.size >= 3 && (bytes[0].toInt() and 0xFF) == 0xEF && (bytes[1].toInt() and 0xFF) == 0xBB &&
                (bytes[2].toInt() and 0xFF) == 0xBF ->
                String(bytes, 3, bytes.size - 3, UTF8)
            else ->
                String(bytes, LATIN1)
        }
    }

    private fun scanXmp(
        raf: RandomAccessFile,
        length: Long,
    ): Pair<String, String>? {
        val headLen = length.coerceAtMost(XMP_SCAN_BYTES.toLong()).toInt()
        extractXmpFromText(readUtf8Range(raf, 0L, headLen))?.let {
            if (it.first.isNotEmpty() || it.second.isNotEmpty()) return it
        }
        if (length > headLen) {
            val tailStart = (length - XMP_SCAN_BYTES).coerceAtLeast(headLen.toLong())
            extractXmpFromText(readUtf8Range(raf, tailStart, (length - tailStart).toInt()))?.let {
                if (it.first.isNotEmpty() || it.second.isNotEmpty()) return it
            }
        }
        return null
    }

    private fun extractXmpFromText(text: String): Pair<String, String>? {
        val start = text.indexOf("<x:xmpmeta")
        if (start < 0) return null
        val end = text.indexOf("</x:xmpmeta>", start)
        val packet = if (end >= 0) text.substring(start, end + 12) else text.substring(start, (start + 64 * 1024).coerceAtMost(text.length))
        val title = extractDcFirstLi(packet, "title")
        val author = extractDcFirstLi(packet, "creator")
        return title to author
    }

    private fun indexOfTag(
        text: String,
        prefix: String,
        fromIndex: Int,
    ): Int {
        var pos = fromIndex
        while (pos < text.length) {
            val hit = text.indexOf(prefix, pos)
            if (hit < 0) return -1
            val afterIdx = hit + prefix.length
            if (afterIdx < text.length) {
                val ch = text[afterIdx]
                if (ch.isWhitespace() || ch == '>' || ch == '/') return hit
            }
            pos = afterIdx
        }
        return -1
    }

    private fun extractDcFirstLi(
        xmp: String,
        tag: String,
    ): String {
        val open = indexOfTag(xmp, "<dc:$tag", 0)
        if (open < 0) return ""
        val close = xmp.indexOf("</dc:$tag>", open)
        if (close < 0) return ""
        val block = xmp.substring(open, close)
        val liStart = indexOfTag(block, "<rdf:li", 0)
        if (liStart < 0) return ""
        val contentStart = block.indexOf('>', liStart)
        if (contentStart < 0) return ""
        val liEnd = block.indexOf("</rdf:li>", contentStart + 1)
        if (liEnd < 0) return ""
        return cleanText(decodeXmlEntities(block.substring(contentStart + 1, liEnd)))
    }

    private fun decodeXmlEntities(raw: String): String {
        if ('&' !in raw) return raw
        return raw.replace(Regex("""&(#x[0-9a-fA-F]+|#\d+|amp|lt|gt|quot|apos);""")) { m ->
            when (val ent = m.groupValues[1]) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                else -> {
                    val code =
                        if (ent.startsWith("#x")) {
                            ent.substring(2).toIntOrNull(16)
                        } else {
                            ent.substring(1).toIntOrNull(10)
                        }
                    if (code != null && code in 1..0x10FFFF && code !in 0xD800..0xDFFF) String(Character.toChars(code)) else m.value
                }
            }
        }
    }

    private fun cleanText(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length.coerceAtMost(MAX_META_CHARS))
        var lastWasSpace = true
        for (ch in raw) {
            if (sb.length >= MAX_META_CHARS) break
            val mapped =
                when {
                    ch == '\n' || ch == '\r' || ch == '\t' || ch == '\u000C' -> ' '
                    ch.code < 0x20 || ch.code == 0x7F -> continue
                    else -> ch
                }
            if (mapped == ' ') {
                if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
            } else {
                sb.append(mapped)
                lastWasSpace = false
            }
        }
        return sb.toString().trim()
    }

    private fun skipLiteralString(
        buffer: ByteArray,
        start: Int,
        limit: Int,
        initialDepth: Int = 0,
    ): Int {
        var i = start
        var depth = initialDepth
        if (depth == 0 && i < limit && buffer[i] == '('.code.toByte()) {
            depth = 1
            i++
        }
        while (i < limit && depth > 0) {
            when (buffer[i].toInt() and 0xFF) {
                '\\'.code -> i += 2
                '('.code -> {
                    depth++
                    i++
                }
                ')'.code -> {
                    depth--
                    i++
                }
                else -> i++
            }
        }
        return i.coerceAtMost(limit)
    }

    private fun skipHexString(
        buffer: ByteArray,
        start: Int,
        limit: Int,
    ): Int {
        var i = start + 1
        while (i < limit && buffer[i] != '>'.code.toByte()) i++
        return (i + 1).coerceAtMost(limit)
    }

    private fun skipWsAndComments(
        buffer: ByteArray,
        start: Int,
        limit: Int,
    ): Int {
        var i = start
        while (i < limit) {
            val b = buffer[i].toInt() and 0xFF
            if (b == '%'.code) {
                while (i < limit && buffer[i] != '\n'.code.toByte() && buffer[i] != '\r'.code.toByte()) i++
            } else if (b == 0 || b == '\t'.code || b == '\n'.code || b == 0x0C || b == '\r'.code || b == ' '.code) {
                i++
            } else {
                break
            }
        }
        return i
    }

    private fun isPdfDelimiterOrWs(b: Byte): Boolean {
        return when (b.toInt() and 0xFF) {
            0, 9, 10, 12, 13, 32,
            '('.code, ')'.code, '<'.code, '>'.code,
            '['.code, ']'.code, '{'.code, '}'.code,
            '/'.code, '%'.code,
            -> true
            else -> false
        }
    }

    private fun hexDigit(c: Char): Int =
        when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

    private fun indexOfBytes(
        haystack: ByteArray,
        needle: ByteArray,
        fromIndex: Int,
    ): Int {
        if (needle.isEmpty()) return fromIndex
        val maxStart = haystack.size - needle.size
        var i = fromIndex.coerceAtLeast(0)
        while (i <= maxStart) {
            var matched = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
            i++
        }
        return -1
    }

    private fun findLineEnd(
        text: String,
        start: Int,
    ): Int {
        var i = start
        while (i < text.length && text[i] != '\n' && text[i] != '\r') i++
        return i
    }

    private fun skipLineEnd(
        text: String,
        pos: Int,
    ): Int {
        var i = pos
        if (i < text.length && text[i] == '\r') i++
        if (i < text.length && text[i] == '\n') i++
        return i
    }

    private fun readBytesRange(
        raf: RandomAccessFile,
        offset: Long,
        count: Int,
    ): ByteArray {
        if (count <= 0) return ByteArray(0)
        val buffer = ByteArray(count)
        raf.seek(offset)
        var read = 0
        while (read < count) {
            val n = raf.read(buffer, read, count - read)
            if (n <= 0) break
            read += n
        }
        return if (read == count) buffer else buffer.copyOf(read)
    }

    private fun readAsciiRange(
        raf: RandomAccessFile,
        offset: Long,
        count: Int,
    ): String = String(readBytesRange(raf, offset, count), LATIN1)

    private fun readUtf8Range(
        raf: RandomAccessFile,
        offset: Long,
        count: Int,
    ): String = String(readBytesRange(raf, offset, count), UTF8)
}
