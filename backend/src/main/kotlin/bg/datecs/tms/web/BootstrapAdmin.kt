package bg.datecs.tms.web

import bg.datecs.tms.audit.AuditWriter
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.SpringApplication
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import kotlin.system.exitProcess

/**
 * Първият администратор в нова инсталация:
 *   TMS_ADMIN_PASSWORD='...' java -jar tms.jar --tms.bootstrap-admin=admin
 * Създава организацията Datecs, ако я няма. Паролата се сменя при първия вход, TOTP се настройва при първия вход.
 * Приложението спира след това. Не презаписва съществуващ потребител.
 */
@Component
class BootstrapAdmin(
    private val jdbc: JdbcClient,
    private val encoder: PasswordEncoder,
    private val policy: PasswordPolicy,
    private val audit: AuditWriter,
    private val tx: TransactionTemplate,
    private val context: ApplicationContext,
    @param:Value("\${tms.bootstrap-admin:}") private val username: String,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) {
        if (username.isBlank()) return
        val code = try {
            create(username.trim(), System.getenv("TMS_ADMIN_PASSWORD").orEmpty())
            0
        } catch (e: Exception) {
            log.error("Bootstrap admin failed: {}", e.message)
            1
        }
        exitProcess(SpringApplication.exit(context, { code }))
    }

    private fun create(username: String, password: String) {
        require(password.isNotEmpty()) { "Set the initial password in TMS_ADMIN_PASSWORD" }
        policy.check(username, password)
        tx.executeWithoutResult {
            val exists = jdbc.sql("SELECT 1 FROM app_user WHERE lower(username) = lower(:u)").param("u", username)
                .query(Int::class.java).optional().isPresent
            require(!exists) { "User $username already exists" }
            val org = jdbc.sql(
                """
                INSERT INTO organization (name, type) VALUES ('Datecs', 'DATECS')
                ON CONFLICT (name) DO UPDATE SET name = EXCLUDED.name RETURNING id
                """,
            ).query(Long::class.java).single()
            val id = jdbc.sql(
                """
                INSERT INTO app_user (organization_id, username, password_hash, role, must_change_password)
                VALUES (:o, :u, :h, 'ADMIN', TRUE) RETURNING id
                """,
            ).param("o", org).param("u", username).param("h", encoder.encode(password)).query(Long::class.java).single()
            audit.write(null, org, "USER_CREATE", "USER", id.toString(), newValue = mapOf("username" to username, "role" to "ADMIN", "bootstrap" to true))
        }
        log.info("Administrator {} created. Sign in, change the password and set up TOTP.", username)
    }
}
