package bg.datecs.tms.applock

import bg.datecs.tms.common.Json
import bg.datecs.tms.common.int
import bg.datecs.tms.common.obj
import bg.datecs.tms.common.parseInstantLenient
import bg.datecs.tms.common.text
import bg.datecs.tms.config.TmsProperties
import bg.datecs.tms.pos.RetCode
import bg.datecs.tms.pos.ordered
import bg.datecs.tms.pos.retOnly
import bg.datecs.tms.pos.snFrom
import bg.datecs.tms.terminal.TerminalRepository
import bg.datecs.tms.terminal.TerminalStatus
import com.fasterxml.jackson.databind.JsonNode
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.SecureRandom
import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime
import java.util.HexFormat
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Паролата за App Lock (tms-app-lock-backend-spec.md, раздел 2): PBKDF2-HMAC-SHA256, UTF-8, 16 байта сол,
 * 32 байта ключ, hex с малки букви. TMS я ползва само за временната парола – останалите хешове идват от терминала.
 */
object AppLockHash {
    const val ITERATIONS = 100_000
    const val SALT_BYTES = 16
    const val KEY_BYTES = 32

    private val HEX = HexFormat.of()
    private val random = SecureRandom()
    private val HASH_RE = Regex("^[0-9a-f]{64}$")
    private val SALT_RE = Regex("^[0-9a-f]{32}$")

    data class Hashed(val hash: String, val salt: String, val iterations: Int)

    fun create(password: String, iterations: Int = ITERATIONS): Hashed {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        return Hashed(HEX.formatHex(derive(password, salt, iterations, KEY_BYTES)), HEX.formatHex(salt), iterations)
    }

    /** PBEKeySpec кодира паролата като UTF-8 (SunJCE PBKDF2KeyImpl). */
    fun derive(password: String, salt: ByteArray, iterations: Int, keyBytes: Int = KEY_BYTES): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, keyBytes * 8)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun isHash(v: String?) = v != null && HASH_RE.matches(v)
    fun isSalt(v: String?) = v != null && SALT_RE.matches(v)
}

/** Временна парола: 8 знака, цифри и главни букви без 0/O и 1/I (32 знака – равномерно разпределение). */
object TemporaryPasswordGenerator {
    const val ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
    const val LENGTH = 8
    private val random = SecureRandom()

    fun generate(): String = buildString(LENGTH) { repeat(LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }
}

data class AppLockRecord(
    val terminalId: Long,
    val hash: String,
    val salt: String,
    val iterations: Int,
    val version: Int,
    val mustChange: Boolean,
    val tempExpiresAt: OffsetDateTime?,
    val hasPrevious: Boolean,
    val updatedAt: OffsetDateTime,
    /** null = TERMINAL */
    val updatedByUser: String?,
) {
    fun tempExpired(now: OffsetDateTime) = mustChange && tempExpiresAt != null && !tempExpiresAt.isAfter(now)

    /** Обектът appLock в checkVer (числа и boolean, не текст). */
    fun toPos(): Map<String, Any?> = ordered(
        "hash" to hash,
        "salt" to salt,
        "iterations" to iterations,
        "version" to version,
        "mustChange" to mustChange,
    )
}

@Repository
class AppLockRepository(private val jdbc: JdbcClient) {

    fun find(terminalId: Long, forUpdate: Boolean = false): AppLockRecord? =
        jdbc.sql(
            """
            SELECT a.terminal_id, a.hash, a.salt, a.iterations, a.version, a.must_change, a.temp_expires_at,
                   a.prev_hash IS NOT NULL AS has_prev, a.updated_at, u.username
            FROM app_lock a LEFT JOIN app_user u ON u.id = a.updated_by
            WHERE a.terminal_id = :t
            """ + if (forUpdate) " FOR UPDATE OF a" else "",
        ).param("t", terminalId).query { rs, _ -> map(rs) }.optional().orElse(null)

    /** Първа парола от терминала. false, ако междувременно е създаден ред. */
    fun insertFromTerminal(terminalId: Long, h: AppLockHash.Hashed): Boolean =
        jdbc.sql(
            """
            INSERT INTO app_lock (terminal_id, hash, salt, iterations, version, must_change, updated_at, updated_by)
            VALUES (:t, :h, :s, :i, 1, FALSE, now(), NULL)
            ON CONFLICT (terminal_id) DO NOTHING
            """,
        ).param("t", terminalId).param("h", h.hash).param("s", h.salt).param("i", h.iterations).update() == 1

    /** Смяна от терминала само при съвпадаща версия (compare-and-set). Изчиства временната парола. */
    fun updateFromTerminal(terminalId: Long, baseVersion: Int, h: AppLockHash.Hashed): Boolean =
        jdbc.sql(
            """
            UPDATE app_lock SET hash = :h, salt = :s, iterations = :i, version = version + 1, must_change = FALSE,
                   temp_expires_at = NULL, prev_hash = NULL, prev_salt = NULL, prev_iterations = NULL,
                   updated_at = now(), updated_by = NULL
            WHERE terminal_id = :t AND version = :v
            """,
        ).param("t", terminalId).param("v", baseVersion)
            .param("h", h.hash).param("s", h.salt).param("i", h.iterations).update() == 1

    /**
     * Временна парола. Пази хеша отпреди нея (ако вече има активна временна – първоначалния),
     * за да се върне при изтичане.
     */
    fun setTemporary(terminalId: Long, h: AppLockHash.Hashed, expiresAt: OffsetDateTime, userId: Long): Int =
        jdbc.sql(
            """
            INSERT INTO app_lock (terminal_id, hash, salt, iterations, version, must_change, temp_expires_at, updated_at, updated_by)
            VALUES (:t, :h, :s, :i, 1, TRUE, :exp, now(), :u)
            ON CONFLICT (terminal_id) DO UPDATE SET
                prev_hash       = CASE WHEN app_lock.must_change THEN app_lock.prev_hash ELSE app_lock.hash END,
                prev_salt       = CASE WHEN app_lock.must_change THEN app_lock.prev_salt ELSE app_lock.salt END,
                prev_iterations = CASE WHEN app_lock.must_change THEN app_lock.prev_iterations ELSE app_lock.iterations END,
                hash = EXCLUDED.hash, salt = EXCLUDED.salt, iterations = EXCLUDED.iterations,
                version = app_lock.version + 1, must_change = TRUE, temp_expires_at = EXCLUDED.temp_expires_at,
                updated_at = now(), updated_by = EXCLUDED.updated_by
            RETURNING version
            """,
        ).param("t", terminalId).param("h", h.hash).param("s", h.salt).param("i", h.iterations)
            .param("exp", expiresAt, Types.TIMESTAMP_WITH_TIMEZONE).param("u", userId)
            .query(Int::class.java).single()

    /** Изтекла временна парола: връща предишния хеш с нова версия (терминалът приема само по-висока). */
    fun restorePrevious(terminalId: Long): Boolean =
        jdbc.sql(
            """
            UPDATE app_lock SET hash = prev_hash, salt = prev_salt, iterations = prev_iterations, version = version + 1,
                   must_change = FALSE, temp_expires_at = NULL, prev_hash = NULL, prev_salt = NULL, prev_iterations = NULL,
                   updated_at = now()
            WHERE terminal_id = :t AND must_change AND prev_hash IS NOT NULL
            """,
        ).param("t", terminalId).update() == 1

    fun insertEvent(terminalId: Long, type: String, at: OffsetDateTime?) {
        jdbc.sql("INSERT INTO app_lock_event (terminal_id, at, type) VALUES (:t, :at, :type)")
            .param("t", terminalId).param("at", at, Types.TIMESTAMP_WITH_TIMEZONE).param("type", type).update()
    }

    private fun map(rs: ResultSet) = AppLockRecord(
        terminalId = rs.getLong("terminal_id"),
        hash = rs.getString("hash"),
        salt = rs.getString("salt"),
        iterations = rs.getInt("iterations"),
        version = rs.getInt("version"),
        mustChange = rs.getBoolean("must_change"),
        tempExpiresAt = rs.getObject("temp_expires_at", OffsetDateTime::class.java),
        hasPrevious = rs.getBoolean("has_prev"),
        updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java),
        updatedByUser = rs.getString("username"),
    )
}

/** App Lock откъм терминала: appLock в checkVer, POST {apiPath}/{sn}/appLock, добавките в saveHB. */
@Service
class AppLockService(
    private val repo: AppLockRepository,
    private val terminals: TerminalRepository,
    private val audit: AuditWriter,
    private val props: TmsProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Текущият запис; изтекла временна парола се заменя с предишния хеш. */
    fun current(terminalId: Long): AppLockRecord? {
        val r = repo.find(terminalId) ?: return null
        if (!r.tempExpired(OffsetDateTime.now()) || !r.hasPrevious) return r
        val locked = repo.find(terminalId, forUpdate = true) ?: return null
        if (locked.tempExpired(OffsetDateTime.now()) && repo.restorePrevious(terminalId)) {
            audit.write(null, null, "APP_LOCK_TEMP_EXPIRED", terminalId.toString(), mapOf("version" to locked.version + 1), null, null)
            return repo.find(terminalId)
        }
        return locked
    }

    /** POST {apiPath}/{sn}/appLock – раздел 4.2. */
    @Transactional
    fun setFromTerminal(sn: String, body: JsonNode, ip: String?): Map<String, Any?> {
        val t = terminals.findBySn(sn) ?: return retOnly(RetCode.INVT, "Unknown terminal")
        val bodySn = snFrom(body)
        if (bodySn != null && bodySn != sn) return retOnly(RetCode.FAIL, "Serial number mismatch.")
        terminals.touch(t.id, ip)
        when (t.status) {
            TerminalStatus.BLOCKED.name -> return retOnly(RetCode.BLOCKED, "Terminal is blocked")
            TerminalStatus.RETIRED.name -> return retOnly(RetCode.INVT, "Terminal is retired")
        }
        if (t.merchant == null) return retOnly(RetCode.NYAS, "Terminal is not assigned to a merchant")

        val req = body.obj("appLock") ?: return retOnly(RetCode.FAIL, "Update failed.")
        val hash = req.text("hash")?.lowercase()
        val salt = req.text("salt")?.lowercase()
        val iterations = req.int("iterations")
        val baseVersion = req.int("baseVersion")
        if (!AppLockHash.isHash(hash) || !AppLockHash.isSalt(salt) || baseVersion == null || baseVersion < 0 ||
            iterations == null || iterations < props.appLock.minIterations || iterations > props.appLock.maxIterations
        ) {
            log.warn("appLock from {} rejected: invalid fields", sn)
            return retOnly(RetCode.FAIL, "Update failed.")
        }
        val h = AppLockHash.Hashed(hash!!, salt!!, iterations)

        val cur = current(t.id)?.let { repo.find(t.id, forUpdate = true) }
        val storedVersion = cur?.version ?: 0
        // Повторена заявка, чийто отговор се е изгубил: същият хеш вече е записан с baseVersion + 1.
        if (cur != null && cur.version == baseVersion + 1 && !cur.mustChange && cur.updatedByUser == null &&
            cur.hash == h.hash && cur.salt == h.salt
        ) {
            return succ(cur.version)
        }
        val saved = baseVersion == storedVersion && if (cur == null) repo.insertFromTerminal(t.id, h) else repo.updateFromTerminal(t.id, baseVersion, h)
        if (!saved) {
            val now = repo.find(t.id)
            log.info("appLock from {} conflict: baseVersion={} stored={}", sn, baseVersion, now?.version ?: 0)
            val res = retOnly(RetCode.VERSION_CONFLICT, "Password changed in TMS.").toMutableMap()
            now?.let { res["appLock"] = it.toPos() }
            return res
        }
        return succ(baseVersion + 1)
    }

    /** saveHB, раздел 4.3: true, ако TMS има по-нова версия от докладваната (→ UAY). */
    fun newerThanReported(terminalId: Long, body: JsonNode): Boolean {
        val reported = body.obj("versions")?.int("appLockVersion") ?: return false
        val cur = current(terminalId) ?: return false
        return cur.version > reported
    }

    /** saveHB, раздел 4.3 b): appLockEvents. Непознатите типове се пропускат. */
    fun storeEvents(terminalId: Long, body: JsonNode) {
        val events = body.get("appLockEvents")?.takeIf { it.isArray } ?: return
        for (e in events.take(MAX_EVENTS)) {
            val type = e.text("type")?.uppercase()?.takeIf { it in EVENT_TYPES } ?: continue
            repo.insertEvent(terminalId, type, parseInstantLenient(e.text("time")))
        }
    }

    private fun succ(version: Int): Map<String, Any?> =
        retOnly(RetCode.SUCC, "Password updated.").toMutableMap().apply { put("appLock", mapOf("version" to version)) }

    private companion object {
        val EVENT_TYPES = setOf("FAILED", "LOCKOUT", "PASSWORD_CHANGED", "TEMP_PASSWORD_USED")
        const val MAX_EVENTS = 100
    }
}

/** Състояние за страницата на терминала (раздел 5). Без хеша. */
data class AppLockStatus(
    val passwordSet: Boolean,
    val mustChange: Boolean,
    val version: Int,
    val updatedAt: OffsetDateTime?,
    /** "TERMINAL" или потребителското име */
    val updatedBy: String?,
    val tempExpiresAt: OffsetDateTime?,
)

data class IssuedTemporaryPassword(val password: String, val version: Int, val expiresAt: OffsetDateTime)

class AppLockDenied(message: String) : RuntimeException(message)

/**
 * Временна парола от Web (раздел 5). Паролата се връща веднъж и не се пази и не се логва.
 * Право: ADMIN и SUPPORT; дистрибутор – само за своите терминали.
 */
@Service
class TemporaryPasswordService(
    private val jdbc: JdbcClient,
    private val repo: AppLockRepository,
    private val appLock: AppLockService,
    private val audit: AuditWriter,
    private val props: TmsProperties,
) {
    @Transactional
    fun issue(terminalId: Long, userId: Long, reason: String, sourceIp: String?): IssuedTemporaryPassword {
        require(reason.isNotBlank()) { "Reason is required" }
        val user = jdbc.sql(
            """
            SELECT u.role, u.enabled, u.organization_id, o.type FROM app_user u JOIN organization o ON o.id = u.organization_id
            WHERE u.id = :u
            """,
        ).param("u", userId).query { rs, _ -> listOf(rs.getString(1), rs.getBoolean(2), rs.getLong(3), rs.getString(4)) }
            .optional().orElseThrow { AppLockDenied("Unknown user") }
        val (role, enabled, userOrg, orgType) = user
        val term = jdbc.sql(
            """
            SELECT t.sn, t.organization_id, m.mid FROM terminal t
                LEFT JOIN location l ON l.id = t.location_id LEFT JOIN merchant m ON m.id = l.merchant_id
            WHERE t.id = :t
            """,
        ).param("t", terminalId).query { rs, _ -> Triple(rs.getString(1), rs.getLong(2), rs.getString(3)) }
            .optional().orElseThrow { IllegalArgumentException("Unknown terminal") }

        if (enabled != true || role !in ROLES) throw AppLockDenied("Not allowed to issue a temporary password")
        if (orgType != "DATECS" && userOrg != term.second) throw AppLockDenied("Terminal belongs to another organization")

        val password = TemporaryPasswordGenerator.generate()
        val expiresAt = OffsetDateTime.now().plus(props.appLock.tempPasswordTtl)
        val version = repo.setTemporary(terminalId, AppLockHash.create(password), expiresAt, userId)
        audit.write(
            userId, term.second, "APP_LOCK_TEMP_PASSWORD", terminalId.toString(),
            mapOf("sn" to term.first, "mid" to term.third, "version" to version, "expiresAt" to expiresAt.toString()),
            reason.trim(), sourceIp,
        )
        return IssuedTemporaryPassword(password, version, expiresAt)
    }

    @Transactional
    fun status(terminalId: Long): AppLockStatus {
        val r = appLock.current(terminalId)
            ?: return AppLockStatus(false, false, 0, null, null, null)
        return AppLockStatus(true, r.mustChange, r.version, r.updatedAt, r.updatedByUser ?: "TERMINAL", r.tempExpiresAt)
    }

    private companion object {
        val ROLES = setOf("ADMIN", "SUPPORT")
    }
}

@Repository
class AuditWriter(private val jdbc: JdbcClient) {
    fun write(userId: Long?, orgId: Long?, action: String, entityId: String?, newValue: Map<String, Any?>?, reason: String?, ip: String?) {
        jdbc.sql(
            """
            INSERT INTO audit_log (user_id, organization_id, action, entity_type, entity_id, new_value, reason, source_ip)
            VALUES (:u, :o, :a, 'TERMINAL', :e, CAST(:v AS jsonb), :r, :ip)
            """,
        ).param("u", userId, Types.BIGINT).param("o", orgId, Types.BIGINT).param("a", action)
            .param("e", entityId, Types.VARCHAR).param("v", newValue?.let(Json::write), Types.VARCHAR)
            .param("r", reason, Types.VARCHAR).param("ip", ip, Types.VARCHAR).update()
    }
}
