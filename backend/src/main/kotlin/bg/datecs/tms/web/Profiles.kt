package bg.datecs.tms.web

import bg.datecs.tms.audit.AuditWriter
import bg.datecs.tms.common.Json
import bg.datecs.tms.pos.SecretKind
import jakarta.servlet.http.HttpServletRequest
import org.springframework.jdbc.core.simple.JdbcClient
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
import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime

val FISERV_PROJECTS = listOf("RDA059", "RDA068", "RDA074", "RDA075")

/**
 * Процесорен профил (F2): общите полета на processorConfig. Терминалът наследява шаблона и пази само своите стойности.
 * organization = null – общ шаблон за всички организации (само Администратор го променя).
 */
data class ProfileView(
    val id: Long,
    val name: String,
    val processor: String,
    val fiservProject: String?,
    val organization: OrganizationRef?,
    val config: Map<String, Any?>,
    val terminals: Int,
    val createdAt: OffsetDateTime,
    val updatedAt: OffsetDateTime,
    /** Дали текущият потребител може да го променя. */
    val editable: Boolean,
)

data class ProfileForm(
    val name: String? = null,
    val processor: String? = null,
    val fiservProject: String? = null,
    /** null = общ шаблон. При създаване от не-Администратор – винаги неговата организация. */
    val organizationId: Long? = null,
    val global: Boolean? = null,
    val config: Map<String, Any?>? = null,
)

data class CopyProfileRequest(val name: String = "", val organizationId: Long? = null, val global: Boolean? = null)

@Service
class ProfileService(private val jdbc: JdbcClient, private val audit: AuditWriter) {

    fun list(u: WebUser, processor: String?): List<ProfileView> {
        val where = mutableListOf("TRUE")
        val params = mutableMapOf<String, Any>()
        u.organizationScope?.let { where += "(p.organization_id IS NULL OR p.organization_id = :scope)"; params["scope"] = it }
        processor?.trim()?.ifBlank { null }?.let { where += "p.processor = :proc"; params["proc"] = it.uppercase() }
        return jdbc.sql("$SELECT WHERE ${where.joinToString(" AND ")} ORDER BY p.processor, p.organization_id NULLS FIRST, lower(p.name)")
            .params(params).query { rs, _ -> rs.toProfile(u) }.list()
    }

    fun get(u: WebUser, id: Long): ProfileView {
        val p = jdbc.sql("$SELECT WHERE p.id = :id").param("id", id).query { rs, _ -> rs.toProfile(u) }
            .optional().orElseThrow { notFound("Profile not found") }
        if (p.organization != null && !u.canSee(p.organization.id)) throw notFound("Profile not found")
        return p
    }

    @Transactional
    fun create(u: WebUser, f: ProfileForm, ip: String?): ProfileView {
        val orgId = targetOrg(u, f.global, f.organizationId)
        val processor = f.processor?.trim()?.uppercase()
        if (processor != "TSYS" && processor != "FISERV") throw badRequest("Processor must be TSYS or FISERV")
        val project = project(processor, f.fiservProject)
        val name = name(f.name)
        uniqueName(name, null)
        val config = validateConfig(f.config ?: emptyMap())
        val id = jdbc.sql(
            """
            INSERT INTO processor_profile (organization_id, processor, fiserv_project, name, config)
            VALUES (:o, :proc, :proj, :name, CAST(:cfg AS jsonb)) RETURNING id
            """,
        ).param("o", orgId, Types.BIGINT).param("proc", processor).param("proj", project, Types.VARCHAR)
            .param("name", name).param("cfg", Json.write(config)).query(Long::class.java).single()
        val p = get(u, id)
        audit.write(u.id, orgId, "PROFILE_CREATE", "PROFILE", id.toString(), newValue = snapshot(p), ip = ip)
        return p
    }

    /** Промяната стига до всички терминали с този профил при следващия checkVer. Процесорът не се сменя. */
    @Transactional
    fun update(u: WebUser, id: Long, f: ProfileForm, ip: String?): ProfileView {
        val before = get(u, id)
        if (!before.editable) throw forbidden("Only an administrator can change a global template")
        if (f.processor != null && f.processor.uppercase() != before.processor) throw badRequest("The processor of a profile cannot change – copy it instead")
        if (f.global != null || f.organizationId != null) throw badRequest("The organization of a profile cannot change – copy it instead")
        val project = if (f.fiservProject != null) project(before.processor, f.fiservProject) else before.fiservProject
        val name = if (f.name != null) name(f.name) else before.name
        uniqueName(name, id)
        val config = if (f.config != null) validateConfig(f.config) else before.config
        jdbc.sql(
            """
            UPDATE processor_profile SET name = :name, fiserv_project = :proj, config = CAST(:cfg AS jsonb), updated_at = now()
            WHERE id = :id
            """,
        ).param("id", id).param("name", name).param("proj", project, Types.VARCHAR).param("cfg", Json.write(config)).update()
        val after = get(u, id)
        audit.write(u.id, before.organization?.id, "PROFILE_UPDATE", "PROFILE", id.toString(), snapshot(before), snapshot(after), ip = ip)
        return after
    }

    @Transactional
    fun copy(u: WebUser, id: Long, req: CopyProfileRequest, ip: String?): ProfileView {
        val src = get(u, id)
        val copy = create(
            u,
            ProfileForm(req.name, src.processor, src.fiservProject, req.organizationId, req.global, src.config),
            ip,
        )
        audit.write(u.id, copy.organization?.id, "PROFILE_COPY", "PROFILE", copy.id.toString(), newValue = mapOf("from" to id, "name" to copy.name), ip = ip)
        return copy
    }

    /** Общ шаблон – само Администратор; иначе своята организация (Администратор – която избере). */
    private fun targetOrg(u: WebUser, global: Boolean?, organizationId: Long?): Long? {
        if (global == true) {
            if (!u.isAdmin) throw forbidden("Only an administrator can create a global template")
            return null
        }
        val org = organizationId ?: u.organizationId
        if (!u.canSee(org)) throw forbidden("You can only create profiles in your organization")
        jdbc.sql("SELECT 1 FROM organization WHERE id = :id").param("id", org).query(Int::class.java).optional()
            .orElseThrow { badRequest("Unknown organization") }
        return org
    }

    private fun project(processor: String, value: String?): String? {
        val p = value?.trim()?.uppercase()?.ifBlank { null }
        return when (processor) {
            "FISERV" -> p?.takeIf { it in FISERV_PROJECTS } ?: throw badRequest("Fiserv project must be one of $FISERV_PROJECTS")
            else -> if (p != null) throw badRequest("Only Fiserv profiles have a project") else null
        }
    }

    private fun name(value: String?): String {
        val n = value?.trim().orEmpty()
        if (n.isEmpty() || n.length > 100) throw badRequest("Name is required (up to 100 characters)")
        return n
    }

    private fun uniqueName(name: String, exceptId: Long?) {
        val exists = jdbc.sql("SELECT 1 FROM processor_profile WHERE lower(name) = lower(:n) AND id <> :id")
            .param("n", name).param("id", exceptId ?: -1).query(Int::class.java).optional().isPresent
        if (exists) throw badRequest("A profile named $name already exists")
    }

    /**
     * Плосък обект: ключ → текст, число или true/false. Тайните (Authentication Code, фактори, DID, GenKey)
     * никога не са в профила – те са на терминала, криптирани.
     */
    fun validateConfig(raw: Map<String, Any?>): Map<String, Any?> {
        if (raw.size > 100) throw badRequest("Too many fields (max 100)")
        val secretKeys = SecretKind.entries.map { it.jsonKey.lowercase() }.toSet()
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in raw) {
            val key = k.trim()
            if (!KEY.matches(key)) throw badRequest("Invalid field name '$key' (letters, digits, _; must start with a letter)")
            if (key.lowercase() in secretKeys) throw badRequest("'$key' is a processor secret – it is set per terminal, not in a profile")
            when (v) {
                null -> continue
                is String -> if (v.length > 500) throw badRequest("Value of '$key' is too long") else out[key] = v
                is Number, is Boolean -> out[key] = v
                else -> throw badRequest("Value of '$key' must be text, a number or true/false")
            }
        }
        return out
    }

    private fun ResultSet.toProfile(u: WebUser): ProfileView {
        val orgId = getObject("organization_id") as Long?
        val org = orgId?.let { OrganizationRef(it, getString("org"), getString("org_type")) }
        return ProfileView(
            getLong("id"), getString("name"), getString("processor"), getString("fiserv_project"), org,
            Json.toMap(getString("config")), getInt("terminals"),
            getObject("created_at", OffsetDateTime::class.java), getObject("updated_at", OffsetDateTime::class.java),
            editable = u.has(Permission.PROFILES_MANAGE) && (u.isAdmin || orgId == u.organizationId),
        )
    }

    private fun snapshot(p: ProfileView) = mapOf(
        "name" to p.name, "processor" to p.processor, "fiservProject" to p.fiservProject,
        "organizationId" to p.organization?.id, "config" to p.config,
    )

    private companion object {
        val KEY = Regex("^[A-Za-z][A-Za-z0-9_]{0,63}$")
        const val SELECT = """
            SELECT p.id, p.name, p.processor, p.fiserv_project, p.organization_id, o.name AS org, o.type AS org_type,
                   p.config::text AS config, p.created_at, p.updated_at,
                   (SELECT count(*) FROM terminal t WHERE t.processor_profile_id = p.id) AS terminals
            FROM processor_profile p LEFT JOIN organization o ON o.id = p.organization_id
        """
    }
}

@RestController
@RequestMapping("/api/profiles")
class ProfileController(private val profiles: ProfileService, private val current: CurrentUser) {

    @GetMapping
    fun list(@RequestParam(required = false) processor: String?) = profiles.list(current.require(Permission.PROFILES_VIEW), processor)

    @GetMapping("/{id}")
    fun get(@PathVariable id: Long) = profiles.get(current.require(Permission.PROFILES_VIEW), id)

    @PostMapping
    fun create(@RequestBody f: ProfileForm, http: HttpServletRequest) =
        profiles.create(current.require(Permission.PROFILES_MANAGE), f, http.remoteAddr)

    @PatchMapping("/{id}")
    fun update(@PathVariable id: Long, @RequestBody f: ProfileForm, http: HttpServletRequest) =
        profiles.update(current.require(Permission.PROFILES_MANAGE), id, f, http.remoteAddr)

    @PostMapping("/{id}/copy")
    fun copy(@PathVariable id: Long, @RequestBody req: CopyProfileRequest, http: HttpServletRequest) =
        profiles.copy(current.require(Permission.PROFILES_MANAGE), id, req, http.remoteAddr)
}
