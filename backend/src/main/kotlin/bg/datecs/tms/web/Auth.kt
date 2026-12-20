package bg.datecs.tms.web

import bg.datecs.tms.audit.AuditWriter
import bg.datecs.tms.config.TmsProperties
import bg.datecs.tms.crypto.SecretCipher
import com.fasterxml.jackson.annotation.JsonInclude
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.io.Serializable
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** TOTP по RFC 6238: HMAC-SHA1, 6 цифри, 30 s, допуск ±1 стъпка, без повторна употреба на код. */
object Totp {
    private const val PERIOD = 30L
    private const val DIGITS = 6
    private val random = SecureRandom()

    fun generateSecret(): String = Base32.encode(ByteArray(20).also(random::nextBytes))

    fun step(at: Instant = Instant.now()): Long = at.epochSecond / PERIOD

    fun code(secret: String, step: Long): String {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(Base32.decode(secret), "HmacSHA1"))
        val h = mac.doFinal(java.nio.ByteBuffer.allocate(8).putLong(step).array())
        val o = h[h.size - 1].toInt() and 0x0f
        val bin = ((h[o].toInt() and 0x7f) shl 24) or ((h[o + 1].toInt() and 0xff) shl 16) or
            ((h[o + 2].toInt() and 0xff) shl 8) or (h[o + 3].toInt() and 0xff)
        return (bin % 1_000_000).toString().padStart(DIGITS, '0')
    }

    /** Стъпката, за която кодът е верен и е по-нова от lastStep; иначе null. */
    fun verify(secret: String, code: String, lastStep: Long?, at: Instant = Instant.now()): Long? {
        val c = code.filter(Char::isDigit)
        if (c.length != DIGITS) return null
        val now = step(at)
        return (now - 1..now + 1).firstOrNull { s ->
            (lastStep == null || s > lastStep) &&
                MessageDigest.isEqual(code(secret, s).toByteArray(), c.toByteArray())
        }
    }

    /**
     * Диагностика: с колко 30-секундни стъпки е разминат кодът (до ±maxSteps), ако е верен за друго време.
     * Показва разлика в часовниците на телефона и сървъра. Не приема кода.
     */
    fun driftSteps(secret: String, code: String, maxSteps: Int = 60, at: Instant = Instant.now()): Int? {
        val c = code.filter(Char::isDigit)
        if (c.length != DIGITS) return null
        val now = step(at)
        return (1..maxSteps).asSequence().flatMap { sequenceOf(-it, it) }
            .firstOrNull { d -> MessageDigest.isEqual(code(secret, now + d).toByteArray(), c.toByteArray()) }
    }

    fun uri(issuer: String, account: String, secret: String): String {
        fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")
        return "otpauth://totp/${enc(issuer)}:${enc(account)}?secret=$secret&issuer=${enc(issuer)}&algorithm=SHA1&digits=$DIGITS&period=$PERIOD"
    }
}

/** RFC 4648 Base32 без '='. */
object Base32 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun encode(data: ByteArray): String = buildString {
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                append(ALPHABET[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) append(ALPHABET[(buffer shl (5 - bits)) and 31])
    }

    fun decode(s: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (ch in s.uppercase()) {
            if (ch == '=' || ch == ' ') continue
            val v = ALPHABET.indexOf(ch)
            require(v >= 0) { "Invalid base32" }
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) {
                out.write((buffer shr (bits - 8)) and 0xff)
                bits -= 8
            }
        }
        return out.toByteArray()
    }
}

/** Вход в две стъпки: паролата е приета, чака се TOTP. Пази се в сесията до 5 минути. */
data class PendingLogin(val userId: Long, val setupSecret: String?, val createdAt: Long, var attempts: Int = 0) : Serializable

data class LoginRequest(val username: String = "", val password: String = "")
data class TotpRequest(val code: String = "")
data class ChangePasswordRequest(val currentPassword: String = "", val newPassword: String = "")

@JsonInclude(JsonInclude.Include.NON_NULL)
data class LoginResponse(
    /** OK, TOTP_REQUIRED или TOTP_SETUP */
    val status: String,
    val otpauthUri: String? = null,
    val secret: String? = null,
)

data class OrganizationRef(val id: Long, val name: String, val type: String)

data class Me(
    val id: Long,
    val username: String,
    val role: Role,
    val organization: OrganizationRef,
    val permissions: List<Permission>,
    val mustChangePassword: Boolean,
)

fun WebUser.toMe() = Me(id, username, role, OrganizationRef(organizationId, organizationName, organizationType), permissions, mustChangePassword)

@Service
class PasswordPolicy(private val props: TmsProperties) {
    fun check(username: String, password: String) {
        val min = props.web.minPasswordLength
        if (password.length < min) throw badRequest("Password must be at least $min characters")
        if (password.length > 128) throw badRequest("Password is too long")
        if (password.equals(username, ignoreCase = true)) throw badRequest("Password must differ from the username")
    }
}

@Service
class AuthService(
    private val jdbc: JdbcClient,
    private val encoder: PasswordEncoder,
    private val cipher: SecretCipher,
    private val audit: AuditWriter,
    private val sessionAuth: SessionAuth,
    private val currentUser: CurrentUser,
    private val policy: PasswordPolicy,
    private val props: TmsProperties,
) {
    private class Account(
        val id: Long,
        val username: String,
        val passwordHash: String,
        val role: Role,
        val orgId: Long,
        val enabled: Boolean,
        val lockedUntil: OffsetDateTime?,
        val totpSecret: ByteArray?,
        val totpLastStep: Long?,
    ) {
        fun locked() = lockedUntil != null && lockedUntil.isAfter(OffsetDateTime.now())
    }

    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)

    /** За непознат потребител хешираме празна парола – времето за отговор е същото. */
    private val dummyHash: String by lazy { encoder.encode("dummy-password-for-timing")!! }

    @Transactional(noRollbackFor = [ApiException::class])
    fun login(req: LoginRequest, request: HttpServletRequest, response: HttpServletResponse): LoginResponse {
        val ip = request.remoteAddr
        request.getSession(false)?.removeAttribute(PENDING)
        val a = account(req.username.trim())
        if (a == null || !a.enabled) {
            encoder.matches(req.password, dummyHash)
            audit.write(null, a?.orgId, "LOGIN_FAILED", "USER", a?.id?.toString(), newValue = mapOf("username" to req.username.take(64)), ip = ip)
            throw invalidCredentials()
        }
        if (a.locked()) throw ApiException(HttpStatus.LOCKED, "Account is temporarily locked. Try again later.")
        if (!encoder.matches(req.password, a.passwordHash)) {
            registerFailure(a, ip)
            throw invalidCredentials()
        }

        val session = request.getSession(true)
        if (a.totpSecret != null) {
            session.setAttribute(PENDING, PendingLogin(a.id, null, System.currentTimeMillis()))
            return LoginResponse("TOTP_REQUIRED")
        }
        if (a.role in TOTP_REQUIRED_ROLES) {
            val secret = Totp.generateSecret()
            session.setAttribute(PENDING, PendingLogin(a.id, secret, System.currentTimeMillis()))
            return LoginResponse("TOTP_SETUP", Totp.uri(props.web.totpIssuer, a.username, secret), secret)
        }
        complete(a, request, response)
        return LoginResponse("OK")
    }

    @Transactional(noRollbackFor = [ApiException::class])
    fun verifyTotp(req: TotpRequest, request: HttpServletRequest, response: HttpServletResponse): LoginResponse {
        val session = request.getSession(false)
        val pending = session?.getAttribute(PENDING) as? PendingLogin
            ?: throw ApiException(HttpStatus.UNAUTHORIZED, "Sign in again")
        if (System.currentTimeMillis() - pending.createdAt > PENDING_TTL_MS) {
            session.removeAttribute(PENDING)
            throw ApiException(HttpStatus.UNAUTHORIZED, "Sign in again")
        }
        val a = accountById(pending.userId)
        if (a == null || !a.enabled || a.locked()) {
            session.removeAttribute(PENDING)
            throw ApiException(HttpStatus.UNAUTHORIZED, "Sign in again")
        }
        val secret = pending.setupSecret ?: cipher.decrypt(a.totpSecret!!)
        val step = Totp.verify(secret, req.code, a.totpLastStep)
        if (step == null) {
            val drift = Totp.driftSteps(secret, req.code)
            if (drift != null) {
                log.warn(
                    "TOTP code of user {} is valid for a time {} s {} the server clock – check the time on the phone and on the server",
                    a.username, kotlin.math.abs(drift) * 30, if (drift < 0) "behind" else "ahead of",
                )
            } else if (Totp.verify(secret, req.code, null) != null) {
                log.warn("TOTP code of user {} was already used – wait for the next code", a.username)
            }
            registerFailure(a, request.remoteAddr)
            pending.attempts++
            if (pending.attempts >= props.web.maxFailedLogins) session.removeAttribute(PENDING) else session.setAttribute(PENDING, pending)
            throw ApiException(HttpStatus.UNAUTHORIZED, "Invalid code. Check that the time on your phone is set automatically.")
        }
        if (pending.setupSecret != null) {
            jdbc.sql("UPDATE app_user SET totp_secret_encrypted = :s, updated_at = now() WHERE id = :id")
                .param("s", cipher.encrypt(pending.setupSecret)).param("id", a.id).update()
            audit.write(a.id, a.orgId, "TOTP_ENROLLED", "USER", a.id.toString(), ip = request.remoteAddr)
        }
        jdbc.sql("UPDATE app_user SET totp_last_step = :st WHERE id = :id").param("st", step).param("id", a.id).update()
        session.removeAttribute(PENDING)
        complete(a, request, response)
        return LoginResponse("OK")
    }

    @Transactional
    fun logout(request: HttpServletRequest) {
        val principal = SecurityContextHolder.getContext().authentication?.principal as? SessionPrincipal
        if (principal != null) {
            val u = currentUser.load(principal.userId)
            audit.write(principal.userId, u?.organizationId, "LOGOUT", "USER", principal.userId.toString(), ip = request.remoteAddr)
        }
        request.getSession(false)?.invalidate()
        SecurityContextHolder.clearContext()
    }

    @Transactional(noRollbackFor = [ApiException::class])
    fun changePassword(req: ChangePasswordRequest, ip: String?) {
        val u = currentUser.require()
        val a = accountById(u.id) ?: throw ApiException(HttpStatus.UNAUTHORIZED, "Not signed in")
        if (!encoder.matches(req.currentPassword, a.passwordHash)) {
            registerFailure(a, ip)
            throw badRequest("Current password is incorrect")
        }
        policy.check(a.username, req.newPassword)
        if (req.newPassword == req.currentPassword) throw badRequest("New password must differ from the current one")
        jdbc.sql("UPDATE app_user SET password_hash = :h, must_change_password = FALSE, updated_at = now() WHERE id = :id")
            .param("h", encoder.encode(req.newPassword)).param("id", a.id).update()
        audit.write(a.id, a.orgId, "PASSWORD_CHANGED", "USER", a.id.toString(), ip = ip)
    }

    private fun complete(a: Account, request: HttpServletRequest, response: HttpServletResponse) {
        jdbc.sql("UPDATE app_user SET failed_logins = 0, locked_until = NULL, last_login_at = now() WHERE id = :id")
            .param("id", a.id).update()
        audit.write(a.id, a.orgId, "LOGIN", "USER", a.id.toString(), ip = request.remoteAddr)
        sessionAuth.signIn(a.id, request, response)
    }

    /** 5 грешни опита (парола или TOTP) → заключване за 15 минути. */
    private fun registerFailure(a: Account, ip: String?) {
        val locked = jdbc.sql(
            """
            UPDATE app_user SET
                locked_until  = CASE WHEN failed_logins + 1 >= :max THEN now() + make_interval(secs => :lock) ELSE locked_until END,
                failed_logins = CASE WHEN failed_logins + 1 >= :max THEN 0 ELSE failed_logins + 1 END
            WHERE id = :id
            RETURNING locked_until IS NOT NULL AND locked_until > now()
            """,
        ).param("max", props.web.maxFailedLogins).param("lock", props.web.lockout.seconds.toDouble()).param("id", a.id)
            .query(Boolean::class.java).single()
        audit.write(a.id, a.orgId, if (locked) "LOGIN_LOCKED" else "LOGIN_FAILED", "USER", a.id.toString(), ip = ip)
    }

    private fun invalidCredentials() = ApiException(HttpStatus.UNAUTHORIZED, "Invalid username or password")

    private fun account(username: String): Account? = query("lower(username) = lower(:v)", username)

    private fun accountById(id: Long): Account? = query("id = :v", id)

    private fun query(where: String, v: Any): Account? = jdbc.sql(
        """
        SELECT id, username, password_hash, role, organization_id,
               enabled AND (SELECT o.enabled FROM organization o WHERE o.id = organization_id) AS enabled,
               locked_until, totp_secret_encrypted, totp_last_step
        FROM app_user WHERE $where
        """,
    ).param("v", v).query { rs, _ ->
        Account(
            rs.getLong(1), rs.getString(2), rs.getString(3), Role.valueOf(rs.getString(4)), rs.getLong(5), rs.getBoolean(6),
            rs.getObject(7, OffsetDateTime::class.java), rs.getBytes(8), rs.getObject(9) as Long?,
        )
    }.optional().orElse(null)

    private companion object {
        const val PENDING = "tms.pendingLogin"
        const val PENDING_TTL_MS = 5 * 60_000L
    }
}

@RestController
@RequestMapping("/api/auth")
class AuthController(private val auth: AuthService, private val currentUser: CurrentUser) {

    @GetMapping("/me")
    fun me(): Me = currentUser.require().toMe()

    @PostMapping("/login")
    fun login(@RequestBody req: LoginRequest, request: HttpServletRequest, response: HttpServletResponse) =
        auth.login(req, request, response)

    @PostMapping("/totp")
    fun totp(@RequestBody req: TotpRequest, request: HttpServletRequest, response: HttpServletResponse) =
        auth.verifyTotp(req, request, response)

    @PostMapping("/logout")
    fun logout(request: HttpServletRequest) = auth.logout(request).let { mapOf("status" to "OK") }

    @PostMapping("/password")
    fun password(@RequestBody req: ChangePasswordRequest, request: HttpServletRequest) =
        auth.changePassword(req, request.remoteAddr).let { mapOf("status" to "OK") }
}
