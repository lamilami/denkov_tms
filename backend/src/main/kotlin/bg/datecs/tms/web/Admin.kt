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
    /** forCampaign=true – всички организации за избора на група терминали в кампания (само с право за кампании). */
    @GetMapping
    fun list(@org.springframework.web.bind.annotation.RequestParam(required = false) forCampaign: Boolean?): List<OrganizationRef> {
        val u = if (forCampaign == true) current.require(Permission.UPDATES_MANAGE) else current.require(Permission.TERMINALS_VIEW)
        val scope = if (forCampaign == true) null else u.organizationScope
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

// ---------- Организации (Администрация) ----------

data class OrganizationView(
    val id: Long,
    val name: String,
    val type: String,
    val contactName: String?,
    val contactPhone: String?,
    val contactEmail: String?,
    val address: String?,
    val notes: String?,
    val enabled: Boolean,
    val users: Int,
    val merchants: Int,
    val terminals: Int,
    val createdAt: OffsetDateTime,
)

/** null = без промяна; празен текст = изтриване. Типът е винаги DISTRIBUTOR – Datecs съществува от началото. */
data class OrganizationForm(
    val name: String? = null,
    val contactName: String? = null,
    val contactPhone: String? = null,
    val contactEmail: String? = null,
    val address: String? = null,
    val notes: String? = null,
    val enabled: Boolean? = null,
)

@Service
class OrganizationAdminService(private val jdbc: JdbcClient, private val audit: AuditWriter) {

    fun list(): List<OrganizationView> = jdbc.sql("$SELECT ORDER BY o.type, lower(o.name)").query { rs, _ -> map(rs) }.list()

    fun get(id: Long): OrganizationView = jdbc.sql("$SELECT WHERE o.id = :id").param("id", id).query { rs, _ -> map(rs) }
        .optional().orElseThrow { notFound("Organization not found") }

    @Transactional
    fun create(admin: WebUser, f: OrganizationForm, ip: String?): OrganizationView {
        val name = name(f.name)
        unique(name, null)
        val id = jdbc.sql(
            """
            INSERT INTO organization (name, type, contact_name, contact_phone, contact_email, address, notes)
            VALUES (:n, 'DISTRIBUTOR', :cn, :cp, :ce, :a, :notes) RETURNING id
            """,
        ).param("n", name).bindContacts(f, null).query(Long::class.java).single()
        val created = get(id)
        audit.write(admin.id, id, "ORGANIZATION_CREATE", "ORGANIZATION", id.toString(), newValue = snapshot(created), ip = ip)
        return created
    }

    @Transactional
    fun update(admin: WebUser, id: Long, f: OrganizationForm, ip: String?): OrganizationView {
        val before = get(id)
        val name = if (f.name != null) name(f.name) else before.name
        unique(name, id)
        val enabled = f.enabled ?: before.enabled
        if (!enabled && before.type == "DATECS") throw badRequest("The Datecs organization cannot be disabled")
        if (!enabled && id == admin.organizationId) throw badRequest("You cannot disable your own organization")
        jdbc.sql(
            """
            UPDATE organization SET name = :n, contact_name = :cn, contact_phone = :cp, contact_email = :ce, address = :a,
                   notes = :notes, enabled = :en, updated_at = now()
            WHERE id = :id
            """,
        ).param("id", id).param("n", name).param("en", enabled).bindContacts(f, before).update()
        val after = get(id)
        audit.write(admin.id, id, "ORGANIZATION_UPDATE", "ORGANIZATION", id.toString(), snapshot(before), snapshot(after), ip = ip)
        return after
    }

    private fun JdbcClient.StatementSpec.bindContacts(f: OrganizationForm, before: OrganizationView?): JdbcClient.StatementSpec {
        val email = text(f.contactEmail, before?.contactEmail, 120)
        if (email != null && !EMAIL.matches(email)) throw badRequest("Invalid e-mail address")
        return param("cn", text(f.contactName, before?.contactName, 100), Types.VARCHAR)
            .param("cp", text(f.contactPhone, before?.contactPhone, 40), Types.VARCHAR)
            .param("ce", email, Types.VARCHAR)
            .param("a", text(f.address, before?.address, 300), Types.VARCHAR)
            .param("notes", text(f.notes, before?.notes, 2000), Types.VARCHAR)
    }

    private fun name(v: String?): String {
        val n = v?.trim().orEmpty()
        if (n.length < 2 || n.length > 100) throw badRequest("Name: 2–100 characters")
        return n
    }

    private fun unique(name: String, exceptId: Long?) {
        val exists = jdbc.sql("SELECT 1 FROM organization WHERE lower(name) = lower(:n) AND id <> :id")
            .param("n", name).param("id", exceptId ?: -1).query(Int::class.java).optional().isPresent
        if (exists) throw badRequest("An organization named $name already exists")
    }

    private fun text(new: String?, old: String?, max: Int): String? {
        val v = if (new != null) new.trim().ifEmpty { null } else old
        if (v != null && v.length > max) throw badRequest("Value '${v.take(20)}…' is longer than $max characters")
        return v
    }

    private fun snapshot(o: OrganizationView) = mapOf(
        "name" to o.name, "type" to o.type, "contactName" to o.contactName, "contactPhone" to o.contactPhone,
        "contactEmail" to o.contactEmail, "address" to o.address, "notes" to o.notes, "enabled" to o.enabled,
    )

    private fun map(rs: java.sql.ResultSet) = OrganizationView(
        rs.getLong("id"), rs.getString("name"), rs.getString("type"), rs.getString("contact_name"), rs.getString("contact_phone"),
        rs.getString("contact_email"), rs.getString("address"), rs.getString("notes"), rs.getBoolean("enabled"),
        rs.getInt("users"), rs.getInt("merchants"), rs.getInt("terminals"), rs.getObject("created_at", OffsetDateTime::class.java),
    )

    private companion object {
        val EMAIL = Regex("""^[^@\s]+@[^@\s]+\.[^@\s]+$""")
        const val SELECT = """
            SELECT o.*,
                   (SELECT count(*) FROM app_user u WHERE u.organization_id = o.id) AS users,
                   (SELECT count(*) FROM merchant m WHERE m.organization_id = o.id) AS merchants,
                   (SELECT count(*) FROM terminal t WHERE t.organization_id = o.id) AS terminals
            FROM organization o
        """
    }
}

@RestController
@RequestMapping("/api/admin/organizations")
class OrganizationAdminController(private val orgs: OrganizationAdminService, private val current: CurrentUser) {

    @GetMapping
    fun list(): List<OrganizationView> = current.require(Permission.ORGANIZATIONS_MANAGE).let { orgs.list() }

    @PostMapping
    fun create(@RequestBody f: OrganizationForm, http: HttpServletRequest) =
        orgs.create(current.require(Permission.ORGANIZATIONS_MANAGE), f, http.remoteAddr)

    @PatchMapping("/{id}")
    fun update(@PathVariable id: Long, @RequestBody f: OrganizationForm, http: HttpServletRequest) =
        orgs.update(current.require(Permission.ORGANIZATIONS_MANAGE), id, f, http.remoteAddr)
}
