package bg.datecs.tms

import bg.datecs.tms.common.Csv
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class CsvTest {

    @Test
    fun `comma, quotes, embedded newlines and empty lines`() {
        val t = Csv.parse("sn,notes\r\nA1,\"hello, \"\"world\"\"\"\r\n\r\nA2,\"two\nlines\"\nA3,\n")
        assertThat(t.delimiter).isEqualTo(',')
        assertThat(t.header).containsExactly("sn", "notes")
        assertThat(t.records.map { it.cells }).containsExactly(listOf("A1", "hello, \"world\""), listOf("A2", "two\nlines"), listOf("A3", ""))
        assertThat(t.records.map { it.line }).containsExactly(2, 4, 6)
    }

    @Test
    fun `semicolon (Excel with Bulgarian settings), BOM, sep line and tabs`() {
        assertThat(Csv.parse("﻿mid;name\n887;Кафе\n").records.single().cells).containsExactly("887", "Кафе")
        assertThat(Csv.parse("sep=;\nmid;name\n1;x,y\n").let { it.header to it.records.single().cells })
            .isEqualTo(listOf("mid", "name") to listOf("1", "x,y"))
        assertThat(Csv.parse("a\tb\n1\t2\n").records.single().cells).containsExactly("1", "2")
    }

    @Test
    fun `UTF-8 or Windows-1251`() {
        assertThat(Csv.decode("Кафе".toByteArray(Charsets.UTF_8))).isEqualTo("Кафе")
        assertThat(Csv.decode("Кафе".toByteArray(charset("windows-1251")))).isEqualTo("Кафе")
        assertThat(Csv.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "x".toByteArray())).isEqualTo("x")
    }

    @Test
    fun `written CSV is formula-safe and reads back the same`() {
        val bytes = Csv.write(listOf("a", "b"), listOf(listOf("=SUM(A1)", "x,\"y\""), listOf("-5", null)))
        val text = String(bytes, Charsets.UTF_8)
        assertThat(text).startsWith("﻿").contains("'=SUM(A1)")
        val back = Csv.parse(Csv.decode(bytes))
        assertThat(back.records.map { it.cells }).containsExactly(listOf("=SUM(A1)", "x,\"y\""), listOf("-5", ""))
    }

    @Test
    fun `broken input is reported`() {
        assertThatThrownBy { Csv.parse("") }.hasMessageContaining("empty")
        assertThatThrownBy { Csv.parse("a,b\n\"open,1\n") }.hasMessageContaining("not closed")
        assertThatThrownBy { Csv.parse("a\n" + (1..11).joinToString("\n") { "x$it" }, maxRecords = 10) }.hasMessageContaining("more than 10")
    }
}
