package bg.datecs.tms

import bg.datecs.tms.config.TmsProperties
import bg.datecs.tms.crypto.MasterKeyCheck
import bg.datecs.tms.crypto.MasterKeyMismatch
import bg.datecs.tms.crypto.SecretCipher
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.springframework.beans.factory.annotation.Autowired

/** Главният ключ трябва да пасва на данните в базата (напр. след възстановяване от архив). */
class MasterKeyCheckTest : PosTestBase() {
    @Autowired lateinit var check: MasterKeyCheck

    @org.junit.jupiter.api.Test
    fun `startup check passes with the right key and fails with another one`() {
        assertThatCode { check.verify() }.doesNotThrowAnyException()

        val other = SecretCipher(TmsProperties(crypto = TmsProperties.Crypto(masterKey = "ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=")))
        jdbc.sql("UPDATE terminal_secret SET value_encrypted = :v").param("v", other.encrypt("x")).update()
        assertThatThrownBy { check.verify() }.isInstanceOf(MasterKeyMismatch::class.java).hasMessageContaining("master key")
    }
}
