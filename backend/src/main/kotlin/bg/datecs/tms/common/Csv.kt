package bg.datecs.tms.common

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * CSV по RFC 4180 с поносимост към Excel:
 * - разделител запетая, точка и запетая (Excel с български настройки) или табулация – разпознава се по заглавния ред;
 *   ред „sep=;“ в началото (Excel) също се приема;
 * - кодиране UTF-8 (с или без BOM) или Windows-1251 (Excel „CSV“ на български Windows);
 * - полета в кавички с нови редове и "" вътре;
 * - водещ апостроф пред = + - @ (защита на Excel от формули) се маха.
 */
object Csv {
    class CsvException(message: String) : RuntimeException(message)

    data class Record(val line: Int, val cells: List<String>)

    data class Table(val header: List<String>, val records: List<Record>, val delimiter: Char)

    private val WINDOWS_1251: Charset = Charset.forName("windows-1251")

    /** UTF-8, ако байтовете са валиден UTF-8; иначе Windows-1251. */
    fun decode(bytes: ByteArray): String {
        val utf8 = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = try {
            utf8.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            String(bytes, WINDOWS_1251)
        }
        return text.removePrefix("﻿")
    }

    fun parse(text: String, maxRecords: Int = 10_000, maxCell: Int = 2_000): Table {
        var src = text.removePrefix("﻿")
        var delimiter: Char? = null
        var lineOffset = 0
        val firstLineEnd = src.indexOfAny(charArrayOf('\r', '\n')).let { if (it < 0) src.length else it }
        val firstLine = src.substring(0, firstLineEnd)
        if (firstLine.trim().lowercase().startsWith("sep=") && firstLine.trim().length == 5) {
            delimiter = firstLine.trim()[4]
            src = src.substring(firstLineEnd).trimStart('\r', '\n')
            lineOffset = 1
        }
        val d = delimiter ?: detectDelimiter(src)
        val records = mutableListOf<Record>()

        val cells = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var wasQuoted = false
        var line = 1 + lineOffset
        var recordLine = line
        var i = 0

        fun endCell() {
            val raw = if (wasQuoted) cell.toString() else cell.toString().trim()
            if (raw.length > maxCell) throw CsvException("Line $recordLine: a value is longer than $maxCell characters")
            cells += unguard(raw)
            cell.setLength(0)
            wasQuoted = false
        }

        fun endRecord() {
            endCell()
            if (cells.any { it.isNotEmpty() }) {
                if (records.size >= maxRecords + 1) throw CsvException("The file has more than $maxRecords rows")
                records += Record(recordLine, cells.toList())
            }
            cells.clear()
        }

        while (i < src.length) {
            val c = src[i]
            if (inQuotes) {
                when {
                    c == '"' && i + 1 < src.length && src[i + 1] == '"' -> {
                        cell.append('"'); i++
                    }
                    c == '"' -> inQuotes = false
                    else -> {
                        if (c == '\n') line++
                        cell.append(c)
                    }
                }
            } else {
                when (c) {
                    '"' -> if (cell.isBlank()) {
                        cell.setLength(0); inQuotes = true; wasQuoted = true
                    } else {
                        cell.append(c)
                    }
                    d -> endCell()
                    '\r', '\n' -> {
                        if (c == '\r' && i + 1 < src.length && src[i + 1] == '\n') i++
                        endRecord()
                        line++
                        recordLine = line
                    }
                    else -> cell.append(c)
                }
            }
            i++
        }
        if (inQuotes) throw CsvException("Line $recordLine: a quoted value is not closed")
        if (cell.isNotEmpty() || cells.isNotEmpty()) endRecord()

        if (records.isEmpty()) throw CsvException("The file is empty")
        return Table(records.first().cells, records.drop(1), d)
    }

    /** Разделителят, който се среща най-често в заглавния ред (извън кавички). */
    private fun detectDelimiter(src: String): Char {
        val counts = mutableMapOf(',' to 0, ';' to 0, '\t' to 0)
        var inQuotes = false
        for (c in src) {
            if (c == '"') inQuotes = !inQuotes
            if (!inQuotes && (c == '\n' || c == '\r')) break
            if (!inQuotes && c in counts) counts[c] = counts.getValue(c) + 1
        }
        return counts.maxByOrNull { it.value }?.takeIf { it.value > 0 }?.key ?: ','
    }

    private fun unguard(v: String): String =
        if (v.length >= 2 && v[0] == '\'' && v[1] in FORMULA_START) v.substring(1) else v

    private val FORMULA_START = setOf('=', '+', '-', '@')

    /**
     * CSV за сваляне: запетая, CRLF, UTF-8 с BOM (Excel го отваря правилно).
     * Стойност, която започва с = + - @ или табулация, получава апостроф отпред – иначе Excel я изпълнява като формула.
     */
    fun write(header: List<String>, rows: List<List<String?>>): ByteArray {
        val sb = StringBuilder("﻿")
        fun cell(v: String?): String {
            var s = v ?: ""
            if (s.isNotEmpty() && (s[0] in FORMULA_START || s[0] == '\t' || s[0] == '\r')) s = "'$s"
            return if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' || it == ';' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
        }
        sb.append(header.joinToString(",") { cell(it) }).append("\r\n")
        for (r in rows) sb.append(r.joinToString(",") { cell(it) }).append("\r\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }
}
