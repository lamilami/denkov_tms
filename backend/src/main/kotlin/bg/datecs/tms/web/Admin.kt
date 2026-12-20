package bg.datecs.tms.web

import bg.datecs.tms.audit.AuditWriter
import com.fasterxml.jackson.databind.JsonNode
import jakarta.servlet.http.HttpServletRequest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.sql.Types
import java.time.OffsetDateTime

data class Page<T>(val items: List<T>, val total: Long, val page: Int, val size: Int)

fun pageSize(size: Int?) = (size ?: 50).coerceIn(1, 200)

// ---------- Потребители ----------

data class UserRow(
    val id: Long,
    val username: String,
    val email: String?,
    val role: Role,
    val organization: OrganizationRef,
    val enabled: Boolean,
    val totpEnrolled: Boolean,
    val lockedUntil: OffsetDateTime?,
    val mustChangePassword: Boolean,
    val lastLoginAt: OffsetDateTime?,
    val createdAt: OffsetDateTime,
)

data class CreateUserRequest(
    val username: String = "",
    val email: String? = null,
    val role: Role? = null,
    val organizationId: Long? = null,
    val password: String = "",
)

data class UpdateUserRequest(
    val email: String? = null,
    val role: Role? = null,
    val organizationId: Long? = null,
    val enabled: Boolean? = null,
)

data class ResetPasswordRequest(val password: String = "")

@Service
class UserAdminService(
    private val jdbc: JdbcClient,
    private val encoder: PasswordEncoder,
    private val audit: AuditWriter,
    private val policy: PasswordPolicy,
) {
    fun list(): List<UserRow> = jdbc.sql("$SELECT ORDER BY lower(u.username)").query { rs, _ -> map(rs) }.list()

    fun get(id: Long): UserRow = jdbc.sql("$SELECT WHERE u.id = :id").param("id", id).query { rs, _ -> map(rs) }
        .optional().orElseThrow { notFound("User not found") }

    @Transactional
    fun create(admin: WebUser, req: CreateUserRequest, ip: String?): UserRow {
        val username = req.username.trim()
        if (!USERNAME.matches(username)) throw badRequest("Username: 3–64 characters, letters, digits, . _ -")
        val role = req.role ?: throw badRequest("Role is required")
        val org = organization(req.organizationId ?: throw badRequest("Organization is required"))
        checkRoleForOrg(role, org)
        policy.check(username, req.password)
        val exists = jdbc.sql("SELECT 1 FROM app_user WHERE lower(username) = lower(:u)").param("u", username)
            .query(Int::class.java).optional().isPresent
        if (exists) throw badRequest("Username already exists")

        val id = jdbc.sql(
            """
            INSERT INTO app_user (organization_id, username, email, password_hash, role, must_change_password)
            VALUES (:o, :u, :e, :h, :r, TRUE) RETURNING id
            """,
        ).param("o", org.id).param("u", username).param("e", req.email?.trim()?.ifBlank { null }, Types.VARCHAR)
            .param("h", encoder.encode(req.password)).param("r", role.name).query(Long::class.java).single()
        val row = get(id)
        audit.write(admin.id, org.id, "USER_CREATE", "USER", id.toString(), newValue = snapshot(row), ip = ip)
        return row
    }

    @Transactional
    fun update(admin: WebUser, id: Long, req: UpdateUserRequest, ip: String?): UserRow {
        val before = get(id)
        if (id == admin.id && (req.role != null && req.role != before.role || req.enabled == false || req.organizationId != null && req.organizationId != before.organization.id)) {
            throw badRequest("You cannot change your own role, organization or disable yourself")
        }
        val role = req.role ?: before.role
        val org = organization(req.organizationId ?: before.organization.id)
        checkRoleForOrg(role, org)
        jdbc.sql(
            """
            UPDATE app_user SET email = :e, role = :r, organization_id = :o, enabled = :en, updated_at = now() WHERE id = :id
            """,
        ).param("e", if (req.email != null) req.email.trim().ifBlank { null } else before.email, Types.VARCHAR)
            .param("r", role.name).param("o", org.id).param("en", req.enabled ?: before.enabled).param("id", id).update()
        val after = get(id)
        audit.write(admin.id, org.id, "USER_UPDATE", "USER", id.toString(), snapshot(before), snapshot(after), ip = ip)
        return after
    }

    /** Нова начална парола: потребителят я сменя при следващия вход. Отключва акаунта. */
    @Transactional
    fun resetPassword(admin: WebUser, id: Long, req: ResetPasswordRequest, ip: String?): UserRow {
        val u = get(id)
        policy.check(u.username, req.password)
        jdbc.sql(
            """
            UPDATE app_user SET password_hash = :h, must_change_password = TRUE, failed_logins = 0, locked_until = NULL,
                   updated_at = now() WHERE id = :id
            """,
        ).param("h", encoder.encode(req.password)).param("id", id).update()
        audit.write(admin.id, u.organization.id, "USER_PASSWORD_RESET", "USER", id.toString(), ip = ip)
        return get(id)
    }

    /** Нов телефон: при следващия вход потребителят сканира нов QR код. */
    @Transactional
    fun resetTotp(admin: WebUser, id: Long, ip: String?): UserRow {
        val u = get(id)
        jdbc.sql("UPDATE app_user SET totp_secret_encrypted = NULL, totp_last_step = NULL, updated_at = now() WHERE id = :id")
            .param("id", id).update()
        audit.write(admin.id, u.organization.id, "USER_TOTP_RESET", "USER", id.toString(), ip = ip)
        return get(id)
    }

    @Transactional
    fun unlock(admin: WebUser, id: Long, ip: String?): UserRow {
        val u = get(id)
        jdbc.sql("UPDATE app_user SET failed_logins = 0, locked_until = NULL, updated_at = now() WHERE id = :id").param("id", id).update()
        audit.write(admin.id, u.organization.id, "USER_UNLOCK", "USER", id.toString(), ip = ip)
        return get(id)
    }

    private fun checkRoleForOrg(role: Role, org: OrganizationRef) {
        if (role in DATECS_ONLY_ROLES && org.type != "DATECS") throw badRequest("Role $role is only for Datecs users")
    }

    private fun organization(id: Long): OrganizationRef =
        jdbc.sql("SELECT id, name, type FROM organization WHERE id = :id").param("id", id)
            .query { rs, _ -> OrganizationRef(rs.getLong(1), rs.getString(2), rs.getString(3)) }
            .optional().orElseThrow { badRequest("Unknown organization") }

    private fun snapshot(u: UserRow) = mapOf(
        "username" to u.username, "email" to u.email, "role" to u.role.name,
        "organizationId" to u.organization.id, "enabled" to u.enabled,
    )

    private fun map(rs: java.sql.ResultSet) = UserRow(
        id = rs.getLong("id"),
        username = rs.getString("username"),
        email = rs.getString("email"),
        role = Role.valueOf(rs.getString("role")),
        organization = OrganizationRef(rs.getLong("organization_id"), rs.getString("org_name"), rs.getString("org_type")),
        enabled = rs.getBoolean("enabled"),
        totpEnrolled = rs.getBoolean("totp"),
        lockedUntil = rs.getObject("locked_until", OffsetDateTime::class.java)?.takeIf { it.isAfter(OffsetDateTime.now()) },
        mustChangePassword = rs.getBoolean("must_change_password"),
        lastLoginAt = rs.getObject("last_login_at", OffsetDateTime::class.java),
        createdAt = rs.getObject("created_at", OffsetDateTime::class.java),
    )

    private companion object {
        val USERNAME = Regex("^[A-Za-z0-9._-]{3,64}$")
        const val SELECT = """
            SELECT u.id, u.username, u.email, u.role, u.organization_id, o.name AS org_name, o.type AS org_type, u.enabled,
                   u.totp_secret_encrypted IS NOT NULL AS totp, u.locked_until, u.must_change_password, u.last_login_at, u.created_at
            FROM app_user u JOIN organization o ON o.id = u.organization_id
        """
    }
}

@RestController
@RequestMapping("/api/admin/users")
class UserAdminController(private val users: UserAdminService, private val current: CurrentUser) {

    @GetMapping
    fun list(): List<UserRow> = current.require(Permission.USERS_MANAGE).let { users.list() }

    @PostMapping
    fun create(@RequestBody req: CreateUserRequest, http: HttpServletRequest) =
        users.create(current.require(Permission.USERS_MANAGE), req, http.remoteAddr)

    @PatchMapping("/{id}")
    fun update(@PathVariable id: Long, @RequestBody req: UpdateUserRequest, http: HttpServletRequest) =
        users.update(current.require(Permission.USERS_MANAGE), id, req, http.remoteAddr)

    @PostMapping("/{id}/reset-password")
    fun resetPassword(@PathVariable id: Long, @RequestBody req: ResetPasswordRequest, http: HttpServletRequest) =
        users.resetPassword(current.require(Permission.USERS_MANAGE), id, req, http.remoteAddr)

    @PostMapping("/{id}/reset-totp")
    fun resetTotp(@PathVariable id: Long, http: HttpServletRequest) =
        users.resetTotp(current.require(Permission.USERS_MANAGE), id, http.remoteAddr)

    @PostMapping("/{id}/unlock")
    fun unlock(@PathVariable id: Long, http: HttpServletRequest) =
        users.unlock(current.require(Permission.USERS_MANAGE), id, http.remoteAddr)
}

// ---------- Организации (за филтри и формуляри) ----------

@RestController
@RequestMapping("/api/organizations")
class OrganizationController(private val jdbc: JdbcClient, private val current: CurrentUser) {
    @GetMapping
    fun list(): List<OrganizationRef> {
        val u = current.require(Permission.TERMINALS_VIEW)
        val scope = u.organizationScope
        return jdbc.sql("SELECT id, name, type FROM organization" + (if (scope != null) " WHERE id = :o" else "") + " ORDER BY type, name")
            .apply { if (scope != null) param("o", scope) }
            .query { rs, _ -> OrganizationRef(rs.getLong(1), rs.getString(2), rs.getString(3)) }.list()
    }
}

// ---------- Одит лог ----------

data class AuditRow(
    val id: Long,
    val at: OffsetDateTime,
    val username: String?,
    val organization: String?,
    val action: String,
    val entityType: String,
    val entityId: String?,
    val oldValue: JsonNode?,
    val newValue: JsonNode?,
    val reason: String?,
    val sourceIp: String?,
)

@RestController
@RequestMapping("/api/audit")
class AuditController(private val jdbc: JdbcClient, private val current: CurrentUser) {

    @GetMapping
    fun list(
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) action: String?,
        @RequestParam(required = false) entityType: String?,
        @RequestParam(required = false) entityId: String?,
        @RequestParam(required = false) username: String?,
    ): Page<AuditRow> {
        val u = current.require(Permission.AUDIT_VIEW)
        val where = mutableListOf("TRUE")
        val params = mutableMapOf<String, Any>()
        u.organizationScope?.let { where += "a.organization_id = :org"; params["org"] = it }
        action?.trim()?.ifBlank { null }?.let { where += "a.action = :action"; params["action"] = it.uppercase() }
        entityType?.trim()?.ifBlank { null }?.let { where += "a.entity_type = :et"; params["et"] = it.uppercase() }
        entityId?.trim()?.ifBlank { null }?.let { where += "a.entity_id = :eid"; params["eid"] = it }
        username?.trim()?.ifBlank { null }?.let { where += "lower(u.username) = lower(:un)"; params["un"] = it }
        val p = (page ?: 0).coerceAtLeast(0)
        val s = pageSize(size)

        val rows = jdbc.sql(
            """
            SELECT a.id, a.at, u.username, o.name AS org, a.action, a.entity_type, a.entity_id,
                   a.old_value::text AS old_value, a.new_value::text AS new_value, a.reason, a.source_ip,
                   count(*) OVER () AS total
            FROM audit_log a
                LEFT JOIN app_user u ON u.id = a.user_id
                LEFT JOIN organization o ON o.id = a.organization_id
            WHERE ${where.joinToString(" AND ")}
            ORDER BY a.at DESC, a.id DESC
            LIMIT :limit OFFSET :offset
            """,
        ).params(params).param("limit", s).param("offset", p * s).query { rs, _ ->
            rs.getLong("total") to AuditRow(
                rs.getLong("id"), rs.getObject("at", OffsetDateTime::class.java), rs.getString("username"), rs.getString("org"),
                rs.getString("action"), rs.getString("entity_type"), rs.getString("entity_id"),
                rs.getString("old_value")?.let(bg.datecs.tms.common.Json.mapper::readTree),
                rs.getString("new_value")?.let(bg.datecs.tms.common.Json.mapper::readTree),
                rs.getString("reason"), rs.getString("source_ip"),
            )
        }.list()
        return Page(rows.map { it.second }, rows.firstOrNull()?.first ?: 0, p, s)
    }
}
