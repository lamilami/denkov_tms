package bg.datecs.tms.common

import java.security.MessageDigest
import java.util.HexFormat

/**
 * Сравнение на версии като "17.0.1", "1.2.3-b45", "V2.10".
 * Сравняват се числовите части отляво надясно; ако някоя страна няма числа – само проверка за различие.
 */
object Versions {
    private val number = Regex("\\d+")

    fun isNewer(candidate: String, current: String?): Boolean {
        if (current.isNullOrBlank()) return true
        val a = parts(candidate)
        val b = parts(current)
        if (a.isEmpty() || b.isEmpty()) return candidate.trim() != current.trim()
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0L }
            val y = b.getOrElse(i) { 0L }
            if (x != y) return x > y
        }
        return false
    }

    private fun parts(v: String): List<Long> =
        number.findAll(v).map { it.value.takeLast(18).toLong() }.toList()
}

object Hashing {
    fun sha256Hex(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
