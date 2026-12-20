package bg.datecs.tms.web

import bg.datecs.tms.audit.AuditWriter
import jakarta.servlet.http.HttpServletRequest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime

data class TerminalModelView(
    val id: Long,
    val name: String,
    val manufacturer: String?,
    val deviceType: String,
    val description: String?,
    val enabled: Boolean,
    /** Колко терминала са от този модел. */
    val terminals: Int,
    /** Колко файла са само за този модел (сред другите). */
    val files: Int,
    val createdAt: OffsetDateTime,
)

/** null = без промяна; празен текст = изтриване. */
data class TerminalModelForm(
    val name: String? = null,
    val manufacturer: String? = null,
    val deviceType: String? = null,
    val description: String? = null,
    val enabled: Boolean? = null,
)

/**
 * Каталог с модели терминали (Администрация → Models). Терминалите, файловете и кампаниите ползват името от каталога –
 * така фърмуер за „DX9000“ не може да се разминава с „dx-9000“ в данните.
 */
@Service
class ModelService(private val jdbc: JdbcClient, private val audit: AuditWriter) {

    fun list(): List<TerminalModelView> = jdbc.sql("$SELECT ORDER BY m.enabled DESC, lower(m.name)").query { rs, _ -> rs.toView() }.list()

    fun get(id: Long): TerminalModelView = jdbc.sql("$SELECT WHERE m.id = :id").param("id", id).query { rs, _ -> rs.toView() }
        .optional().orElseThrow { notFound("Model not found") }

    /**
     * Името от каталога за въведената стойност (без значение от главни/малки букви); празно → null.
     * forNew = true: моделът трябва да е активен (за нов терминал или смяна на модела).
     */
    fun canonical(value: String?, forNew: Boolean): String? {
        val v = value?.trim()?.ifEmpty { null } ?: return null
        val (name, enabled) = jdbc.sql("SELECT name, enabled FROM terminal_model WHERE lower(name) = lower(:n)").param("n", v)
            .query { rs, _ -> rs.getString(1) to rs.getBoolean(2) }.optional()
            .orElseThrow { badRequest("Unknown model $v – an administrator adds models under Administration → Models") }
        if (forNew && !enabled) throw badRequest("Model $name is no longer in use – choose another model")
        return name
    }

    fun canonicalList(values: Collection<String>): List<String> =
        values.mapNotNull { canonical(it, forNew = false) }.distinctBy { it.lowercase() }

    @Transactional
    fun create(admin: WebUser, f: TerminalModelForm, ip: String?): TerminalModelView {
        val name = validName(f.name)
        unique(name, null)
        val id = jdbc.sql(
            """
            INSERT INTO terminal_model (name, manufacturer, device_type, description, enabled)
            VALUES (:n, :m, :t, :d, :e) RETURNING id
            """,
        ).param("n", name).param("m", text(f.manufacturer, null, 60), Types.VARCHAR).param("t", deviceType(f.deviceType) ?: "ANDROID")
            .param("d", text(f.description, null, 500), Types.VARCHAR).param("e", f.enabled ?: true)
            .query(Long::class.java).single()
        val created = get(id)
        audit.write(admin.id, null, "MODEL_CREATE", "MODEL", id.toString(), newValue = snapshot(created), ip = ip)
        return created
    }

    /** Преименуване: терминалите, файловете и групите на кампаниите с този модел получават новото име. */
    @Transactional
    fun update(admin: WebUser, id: Long, f: TerminalModelForm, ip: String?): TerminalModelView {
        val before = get(id)
        // Същото име не се проверява наново (стари имена от данните може да не следват правилото).
        val name = f.name?.trim()?.takeIf { it != before.name }?.let { validName(it) } ?: before.name
        unique(name, id)
        jdbc.sql(
            """
            UPDATE terminal_model SET name = :n, manufacturer = :m, device_type = :t, description = :d, enabled = :e, updated_at = now()
            WHERE id = :id
            """,
        ).param("id", id).param("n", name).param("m", text(f.manufacturer, before.manufacturer, 60), Types.VARCHAR)
            .param("t", deviceType(f.deviceType) ?: before.deviceType).param("d", text(f.description, before.description, 500), Types.VARCHAR)
            .param("e", f.enabled ?: before.enabled).update()

        var renamed = mapOf<String, Int>()
        if (name != before.name) {
            val params = mapOf("old" to before.name, "new" to name)
            val terminals = jdbc.sql("UPDATE terminal SET model = :new, updated_at = now() WHERE lower(model) = lower(:old)").params(params).update()
            val files = jdbc.sql(
                """
                UPDATE package_file SET models = (
                    SELECT jsonb_agg(CASE WHEN lower(x) = lower(:old) THEN :new ELSE x END) FROM jsonb_array_elements_text(models) AS x)
                WHERE EXISTS (SELECT 1 FROM jsonb_array_elements_text(models) AS x WHERE lower(x) = lower(:old))
                """,
            ).params(params).update()
            val campaigns = jdbc.sql(
                """
                UPDATE campaign SET updated_at = now(), target = jsonb_set(target, '{models}', (
                    SELECT jsonb_agg(CASE WHEN lower(x) = lower(:old) THEN :new ELSE x END) FROM jsonb_array_elements_text(target -> 'models') AS x))
                WHERE jsonb_typeof(target -> 'models') = 'array'
                  AND EXISTS (SELECT 1 FROM jsonb_array_elements_text(target -> 'models') AS x WHERE lower(x) = lower(:old))
                """,
            ).params(params).update()
            renamed = mapOf("terminals" to terminals, "files" to files, "campaigns" to campaigns)
        }
        val after = get(id)
        audit.write(admin.id, null, "MODEL_UPDATE", "MODEL", id.toString(), snapshot(before), snapshot(after) + ("renamedIn" to renamed), ip = ip)
        return after
    }

    /** Само модел, който никъде не се ползва; иначе – деактивиране. */
    @Transactional
    fun delete(admin: WebUser, id: Long, ip: String?) {
        val m = get(id)
        val campaigns = jdbc.sql(
            "SELECT count(*) FROM campaign WHERE EXISTS (SELECT 1 FROM jsonb_array_elements_text(COALESCE(target -> 'models', '[]'::jsonb)) AS x WHERE lower(x) = lower(:n))",
        ).param("n", m.name).query(Long::class.java).single()
        if (m.terminals > 0 || m.files > 0 || campaigns > 0) {
            throw badRequest("${m.name} is used by ${m.terminals} terminal(s), ${m.files} file(s) and $campaigns campaign(s) – deactivate it instead")
        }
        jdbc.sql("DELETE FROM terminal_model WHERE id = :id").param("id", id).update()
        audit.write(admin.id, null, "MODEL_DELETE", "MODEL", id.toString(), oldValue = snapshot(m), ip = ip)
    }

    private fun validName(v: String?): String {
        val n = v?.trim().orEmpty()
        if (!NAME.matches(n)) throw badRequest("Model name: 1–32 letters, digits, spaces, '.', '_' or '-'")
        return n
    }

    private fun unique(name: String, exceptId: Long?) {
        val exists = jdbc.sql("SELECT 1 FROM terminal_model WHERE lower(name) = lower(:n) AND id <> :id")
            .param("n", name).param("id", exceptId ?: -1).query(Int::class.java).optional().isPresent
        if (exists) throw badRequest("Model $name already exists")
    }

    private fun deviceType(v: String?): String? {
        val t = v?.trim()?.uppercase()?.ifEmpty { null } ?: return null
        if (t !in setOf("ANDROID", "NON_ANDROID")) throw badRequest("Device type must be ANDROID or NON_ANDROID")
        return t
    }

    private fun text(new: String?, old: String?, max: Int): String? {
        val v = if (new != null) new.trim().ifEmpty { null } else old
        if (v != null && v.length > max) throw badRequest("Value '${v.take(20)}…' is longer than $max characters")
        return v
    }

    private fun snapshot(m: TerminalModelView) = mapOf(
        "name" to m.name, "manufacturer" to m.manufacturer, "deviceType" to m.deviceType, "description" to m.description, "enabled" to m.enabled,
    )

    private fun ResultSet.toView() = TerminalModelView(
        getLong("id"), getString("name"), getString("manufacturer"), getString("device_type"), getString("description"),
        getBoolean("enabled"), getInt("terminals"), getInt("files"), getObject("created_at", OffsetDateTime::class.java),
    )

    private companion object {
        val NAME = Regex("^[A-Za-z0-9][A-Za-z0-9 ._-]{0,31}$")
        const val SELECT = """
            SELECT m.*,
                   (SELECT count(*) FROM terminal t WHERE lower(t.model) = lower(m.name)) AS terminals,
                   (SELECT count(*) FROM package_file f
                    WHERE EXISTS (SELECT 1 FROM jsonb_array_elements_text(f.models) AS x WHERE lower(x) = lower(m.name))) AS files
            FROM terminal_model m
        """
    }
}

@RestController
@RequestMapping("/api")
class ModelController(private val models: ModelService, private val current: CurrentUser) {

    /** За падащите списъци (нов терминал, файл, кампания) – всеки влязъл потребител. */
    @GetMapping("/models")
    fun list(): List<TerminalModelView> = current.require(Permission.TERMINALS_VIEW).let { models.list() }

    @PostMapping("/admin/models")
    fun create(@RequestBody f: TerminalModelForm, http: HttpServletRequest) =
        models.create(current.require(Permission.MODELS_MANAGE), f, http.remoteAddr)

    @PatchMapping("/admin/models/{id}")
    fun update(@PathVariable id: Long, @RequestBody f: TerminalModelForm, http: HttpServletRequest) =
        models.update(current.require(Permission.MODELS_MANAGE), id, f, http.remoteAddr)

    @DeleteMapping("/admin/models/{id}")
    fun delete(@PathVariable id: Long, http: HttpServletRequest) =
        models.delete(current.require(Permission.MODELS_MANAGE), id, http.remoteAddr).let { mapOf("status" to "OK") }
}
