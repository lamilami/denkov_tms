package bg.datecs.tms.crypto

import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationStartedEvent
import org.springframework.context.event.EventListener
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

class MasterKeyMismatch(message: String) : IllegalStateException(message)

/**
 * При старт: разшифрова по една процесорна тайна и една TOTP тайна. Ако главният ключ не е този,
 * с който са записани (напр. база от архив + друг ключ), приложението спира – иначе терминалите
 * биха получили грешка вместо конфигурация, а потребителите не биха могли да влязат.
 */
@Component
class MasterKeyCheck(private val jdbc: JdbcClient, private val cipher: SecretCipher) {
    private val log = LoggerFactory.getLogger(javaClass)

    @EventListener(ApplicationStartedEvent::class)
    fun onStart() = verify()

    fun verify() {
        val samples = jdbc.sql(
            """
            (SELECT 'terminal_secret' AS src, value_encrypted AS v FROM terminal_secret LIMIT 1)
            UNION ALL
            (SELECT 'app_user.totp', totp_secret_encrypted FROM app_user WHERE totp_secret_encrypted IS NOT NULL LIMIT 1)
            """,
        ).query { rs, _ -> rs.getString(1) to rs.getBytes(2) }.list()
        for ((src, blob) in samples) {
            try {
                cipher.decrypt(blob)
            } catch (e: Exception) {
                throw MasterKeyMismatch(
                    "The TMS master key does not match the data in the database ($src cannot be decrypted). " +
                        "Start with the key that was used when the data (or the restored backup) was written.",
                )
            }
        }
        if (samples.isNotEmpty()) log.info("Master key verified against {} encrypted value(s)", samples.size)
    }
}
