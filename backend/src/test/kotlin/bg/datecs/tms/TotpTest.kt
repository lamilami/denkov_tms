package bg.datecs.tms

import bg.datecs.tms.web.Base32
import bg.datecs.tms.web.Totp
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

/** TOTP срещу официалните вектори на RFC 6238 (Appendix B, SHA1) – последните 6 цифри на 8-цифрените кодове. */
class TotpTest {
    private val secret = Base32.encode("12345678901234567890".toByteArray())

    @Test
    fun `matches RFC 6238 test vectors`() {
        assertThat(secret).isEqualTo("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ")
        val vectors = mapOf(59L to "287082", 1111111109L to "081804", 1111111111L to "050471", 1234567890L to "005924", 2000000000L to "279037")
        for ((t, code) in vectors) {
            assertThat(Totp.code(secret, t / 30)).`as`("T=$t").isEqualTo(code)
        }
    }

    @Test
    fun `accepts one step of clock difference, reports larger drift`() {
        val at = Instant.ofEpochSecond(1_800_000_000)
        val now = Totp.step(at)
        assertThat(Totp.verify(secret, Totp.code(secret, now - 1), null, at)).isEqualTo(now - 1)
        assertThat(Totp.verify(secret, Totp.code(secret, now - 12), null, at)).isNull()
        assertThat(Totp.driftSteps(secret, Totp.code(secret, now - 12), at = at)).isEqualTo(-12)
        assertThat(Base32.decode(Base32.encode(ByteArray(20) { it.toByte() }))).containsExactly(*ByteArray(20) { it.toByte() })
    }
}
