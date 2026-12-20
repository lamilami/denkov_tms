package bg.datecs.tms

import bg.datecs.tms.common.Json
import bg.datecs.tms.common.Versions
import bg.datecs.tms.common.bool
import bg.datecs.tms.common.obj
import bg.datecs.tms.common.text
import bg.datecs.tms.config.TmsProperties
import bg.datecs.tms.crypto.SecretCipher
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class VersionsTest {
    @Test
    fun `numeric comparison`() {
        assertThat(Versions.isNewer("17.0.1", "17.0.0")).isTrue()
        assertThat(Versions.isNewer("17.0.10", "17.0.9")).isTrue()
        assertThat(Versions.isNewer("17.0.0", "17.0.0")).isFalse()
        assertThat(Versions.isNewer("17.0", "17.0.0")).isFalse()
        assertThat(Versions.isNewer("16.9.9", "17.0.0")).isFalse()
        assertThat(Versions.isNewer("1.0.0", null)).isTrue()
        assertThat(Versions.isNewer("abc", "abd")).isTrue()
    }
}

class JsonToleranceTest {
    @Test
    fun `variant names and textual booleans`() {
        val n = Json.parseOrNull("""{"xParams":{"autoRkl":"true","dataWireUrl":"u"}}""")!!
        val x = n.obj("xparams")!!
        assertThat(x.bool("autoRkl")).isTrue()
        assertThat(x.text("datawireUrl")).isEqualTo("u")
        assertThat(Json.parseOrNull("{broken")).isNull()
        assertThat(Json.parseOrNull("")!!.isObject).isTrue()
    }
}

class SecretCipherTest {
    private val key = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="

    @Test
    fun `round trip with random IV`() {
        val c = SecretCipher(TmsProperties(crypto = TmsProperties.Crypto(masterKey = key)))
        val a = c.encrypt("secret")
        val b = c.encrypt("secret")
        assertThat(a).isNotEqualTo(b)
        assertThat(c.decrypt(a)).isEqualTo("secret")
    }

    @Test
    fun `tampering is detected`() {
        val c = SecretCipher(TmsProperties(crypto = TmsProperties.Crypto(masterKey = key)))
        val a = c.encrypt("secret")
        a[a.size - 1] = (a[a.size - 1].toInt() xor 1).toByte()
        assertThatThrownBy { c.decrypt(a) }.isInstanceOf(Exception::class.java)
    }

    @Test
    fun `missing key fails fast`() {
        assertThatThrownBy { SecretCipher(TmsProperties()) }.hasMessageContaining("master key")
    }
}
