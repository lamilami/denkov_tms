package bg.datecs.tms.web

import bg.datecs.tms.audit.AuditWriter
import bg.datecs.tms.common.Json
import bg.datecs.tms.common.Versions
import bg.datecs.tms.update.APP_IDENTIFIERS
import bg.datecs.tms.update.CampaignTarget
import bg.datecs.tms.update.PackageStorage
import com.fasterxml.jackson.module.kotlin.readValue
import jakarta.servlet.http.HttpServletRequest
import org.springframework.core.io.FileSystemResource
import org.springframework.core.io.Resource
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import java.nio.file.Files
import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime

// ---------- Файлове ----------

data class FileView(
    val id: Long,
    val appIdentifier: String,
    val version: String,
    val size: Long,
    val md5: String,
    val sha256: String,
    val originalName: String?,
    val status: String,
    val environment: String,
    val models: List<String>,
    val notes: String?,
    val createdBy: String?,
    val createdAt: OffsetDateTime,
    val publishedAt: OffsetDateTime?,
    val campaigns: Int,
    val activeCampaigns: Int,
)

/**
 * Файлове за обновяване (F3): APK, фърмуер, PIN pad, EMV конфигурации и CA ключове. Съдържанието е неизменяемо –
 * нова версия = нов файл. Чернова → публикуван (може да се ползва в кампания) → архивиран.
 */
@Service
class FileService(private val jdbc: JdbcClient, private val storage: PackageStorage, private val audit: AuditWriter) {

    fun list(app: String?, status: String?): List<FileView> {
        val where = mutableListOf("TRUE")
        val params = mutableMapOf<String, Any>()
        app?.trim()?.ifBlank { null }?.let { where += "f.app_identifier = :app"; params["app"] = it.uppercase() }
        status?.trim()?.ifBlank { null }?.let { where += "f.status = :st"; params["st"] = it.uppercase() }
        return jdbc.sql("$SELECT WHERE ${where.joinToString(" AND ")} ORDER BY f.created_at DESC, f.id DESC")
            .params(params).query { rs, _ -> rs.toFile() }.list()
    }

    fun get(id: Long): FileView = jdbc.sql("$SELECT WHERE f.id = :id").param("id", id).query { rs, _ -> rs.toFile() }
        .optional().orElseThrow { notFound("File not found") }

    fun upload(
        u: WebUser, file: MultipartFile, appIdentifier: String, version: String, environment: String?, models: String?, notes: String?, ip: String?,
    ): FileView {
        val app = appIdentifier.trim().uppercase()
        if (app !in APP_IDENTIFIERS) throw badRequest("Type must be one of ${APP_IDENTIFIERS.sorted().joinToString()}")
        val ver = version.trim()
        if (!VERSION.matches(ver)) throw badRequest("Version: 1–40 letters, digits, '.', '_' or '-'")
        val env = environment?.trim()?.uppercase()?.ifEmpty { null } ?: "PRODUCTION"
        if (env !in setOf("PRODUCTION", "DEVELOPMENT")) throw badRequest("Environment must be PRODUCTION or DEVELOPMENT")
        val modelList = models?.split(',', ';')?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct().orEmpty()
        if (modelList.any { !MODEL.matches(it) }) throw badRequest("Models: names of up to 32 letters, digits, spaces, '-' or '_', separated by commas")
        if (file.isEmpty) throw badRequest("The file is empty")
        val exists = jdbc.sql("SELECT 1 FROM package_file WHERE app_identifier = :a AND version = :v").param("a", app).param("v", ver)
            .query(Int::class.java).optional().isPresent
        if (exists) throw badRequest("$app $ver already exists – files cannot be replaced; upload it as a new version")

        val tmp = Files.createTempFile("tms-upload", ".bin")
        try {
            file.transferTo(tmp)
            val id = storage.register(
                tmp, app, ver, notes?.trim()?.ifEmpty { null }?.take(2000), publish = false,
                environment = env, models = modelList, originalName = file.originalFilename?.take(200), createdBy = u.id,
            )
            val view = get(id)
            audit.write(
                u.id, null, "FILE_UPLOAD", "FILE", id.toString(),
                newValue = mapOf(
                    "appIdentifier" to app, "version" to ver, "size" to view.size, "sha256" to view.sha256,
                    "environment" to env, "models" to modelList, "originalName" to view.originalName,
                ),
                ip = ip,
            )
            return view
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    @Transactional
    fun publish(u: WebUser, id: Long, ip: String?): FileView {
        val f = get(id)
        if (f.status != "DRAFT") throw badRequest("Only a draft can be published")
        storage.publish(id)
        audit.write(u.id, null, "FILE_PUBLISH", "FILE", id.toString(), newValue = mapOf("appIdentifier" to f.appIdentifier, "version" to f.version), ip = ip)
        return get(id)
    }

    /** Архивиран файл не може да се ползва в нови кампании. Не се архивира, докато кампания го разпространява. */
    @Transactional
    fun archive(u: WebUser, id: Long, ip: String?): FileView {
        val f = get(id)
        if (f.status == "ARCHIVED") throw badRequest("The file is already archived")
        if (f.activeCampaigns > 0) throw badRequest("${f.activeCampaigns} running campaign(s) use this file – finish or cancel them first")
        jdbc.sql("UPDATE package_file SET status = 'ARCHIVED' WHERE id = :id").param("id", id).update()
        audit.write(u.id, null, "FILE_ARCHIVE", "FILE", id.toString(), newValue = mapOf("appIdentifier" to f.appIdentifier, "version" to f.version), ip = ip)
        return get(id)
    }

    fun content(id: Long): Pair<FileView, Resource> {
        val f = get(id)
        val path = jdbc.sql("SELECT storage_path FROM package_file WHERE id = :id").param("id", id).query(String::class.java).single()
            .let(storage::resolve)
        if (!Files.isRegularFile(path)) throw ApiException(HttpStatus.GONE, "The file content is missing on the server")
        return f to FileSystemResource(path)
    }

    private fun ResultSet.toFile() = FileView(
        getLong("id"), getString("app_identifier"), getString("version"), getLong("size"), getString("md5"), getString("sha256"),
        getString("original_name"), getString("status"), getString("environment"), Json.mapper.readValue(getString("models")),
        getString("notes"), getString("created_by_name"), getObject("created_at", OffsetDateTime::class.java),
        getObject("published_at", OffsetDateTime::class.java), getInt("campaigns"), getInt("active_campaigns"),
    )

    private companion object {
        val VERSION = Regex("^[A-Za-z0-9._-]{1,40}$")
        val MODEL = Regex("^[A-Za-z0-9 _-]{1,32}$")
        const val SELECT = """
            SELECT f.*, f.models::text AS models, u.username AS created_by_name,
                   (SELECT count(*) FROM campaign c WHERE c.package_file_id = f.id) AS campaigns,
                   (SELECT count(*) FROM campaign c WHERE c.package_file_id = f.id AND c.status IN ('ACTIVE', 'PAUSED')) AS active_campaigns
            FROM package_file f LEFT JOIN app_user u ON u.id = f.created_by
        """
    }
}

// ---------- Кампании ----------

data class FileRef(val id: Long, val appIdentifier: String, val version: String, val environment: String, val models: List<String>)

data class CampaignCounts(
    /** Терминали, които трябва да получат файла (отговарят на групата, активни, съвместими). */
    val targeted: Int,
    /** Още не са проверили (или са офлайн). */
    val waiting: Int,
    /** Вече имат тази или по-нова версия. */
    val upToDate: Int,
    val offered: Int,
    val downloaded: Int,
    val succeeded: Int,
    val failed: Int,
)

data class CampaignView(
    val id: Long,
    val name: String,
    val file: FileRef,
    val target: CampaignTarget,
    val targetSummary: String,
    val priority: Int,
    val startsAt: OffsetDateTime,
    val status: String,
    val notes: String?,
    val createdBy: String?,
    val createdAt: OffsetDateTime,
    val finishedAt: OffsetDateTime?,
    val counts: CampaignCounts,
)

data class CampaignForm(
    val name: String = "",
    val fileId: Long? = null,
    val target: CampaignTarget = CampaignTarget(),
    val priority: Int? = null,
    val startsAt: OffsetDateTime? = null,
    val notes: String? = null,
    /** true = веднага активна; false = чернова. */
    val start: Boolean = false,
)

data class TargetPreview(val targeted: Int, val incompatible: Int, val sample: List<String>)

data class CampaignTerminal(
    val id: Long,
    val sn: String,
    val model: String?,
    val organization: String,
    val merchant: String?,
    val reportedVersion: String?,
    val state: String,
    val offeredAt: OffsetDateTime?,
    val finishedAt: OffsetDateTime?,
    val description: String?,
    val lastSeenAt: OffsetDateTime?,
)

data class CampaignActionRequest(val action: String = "")

/**
 * Кампания (F4): публикуван файл + група терминали + старт. Терминалът получава файла в checkVer и UAY в heartbeat.
 * Напредъкът се смята по терминал: чака / предложен / свален / успех / грешка / вече има версията.
 */
@Service
class CampaignWebService(private val jdbc: JdbcClient, private val files: FileService, private val audit: AuditWriter) {

    fun list(u: WebUser): List<CampaignView> =
        jdbc.sql("$SELECT ORDER BY (c.status IN ('ACTIVE', 'PAUSED', 'DRAFT')) DESC, c.created_at DESC LIMIT 200")
            .query { rs, _ -> rs.toBase() }.list().map { it.toView(u) }

    fun get(u: WebUser, id: Long): CampaignView = base(id).toView(u)

    fun preview(u: WebUser, target: CampaignTarget, fileId: Long?): TargetPreview {
        val t = normalize(target)
        val file = fileId?.let { files.get(it) }
        val all = matching(u, t)
        val compatible = if (file == null) all else all.filter { compatible(file.environment, file.models, it.environment, it.model) }
        return TargetPreview(compatible.size, all.size - compatible.size, compatible.take(20).map { it.sn })
    }

    @Transactional
    fun create(u: WebUser, f: CampaignForm, ip: String?): CampaignView {
        val name = f.name.trim()
        if (name.isEmpty() || name.length > 100) throw badRequest("Name is required (up to 100 characters)")
        val exists = jdbc.sql("SELECT 1 FROM campaign WHERE lower(name) = lower(:n)").param("n", name).query(Int::class.java).optional().isPresent
        if (exists) throw badRequest("A campaign named $name already exists")
        val file = files.get(f.fileId ?: throw badRequest("Choose a file"))
        if (file.status != "PUBLISHED") throw badRequest("Only a published file can be distributed")
        val target = normalize(f.target)
        val priority = f.priority ?: 1
        if (priority !in 1..99) throw badRequest("Install order must be 1–99")
        val id = jdbc.sql(
            """
            INSERT INTO campaign (name, package_file_id, target, starts_at, status, created_by, priority, notes)
            VALUES (:n, :f, CAST(:t AS jsonb), COALESCE(:s, now()), :st, :u, :p, :notes) RETURNING id
            """,
        ).param("n", name).param("f", file.id).param("t", Json.write(target)).param("s", f.startsAt, Types.TIMESTAMP_WITH_TIMEZONE)
            .param("st", if (f.start) "ACTIVE" else "DRAFT").param("u", u.id).param("p", priority)
            .param("notes", f.notes?.trim()?.ifEmpty { null }?.take(2000), Types.VARCHAR)
            .query(Long::class.java).single()
        val view = get(u, id)
        audit.write(
            u.id, null, "CAMPAIGN_CREATE", "CAMPAIGN", id.toString(),
            newValue = mapOf(
                "name" to name, "file" to "${file.appIdentifier} ${file.version}", "target" to view.targetSummary,
                "targeted" to view.counts.targeted, "status" to view.status, "priority" to priority, "startsAt" to view.startsAt.toString(),
            ),
            ip = ip,
        )
        return view
    }

    @Transactional
    fun action(u: WebUser, id: Long, action: String, ip: String?): CampaignView {
        val c = base(id)
        val (from, to) = when (action.uppercase()) {
            "START" -> setOf("DRAFT") to "ACTIVE"
            "PAUSE" -> setOf("ACTIVE") to "PAUSED"
            "RESUME" -> setOf("PAUSED") to "ACTIVE"
            "COMPLETE" -> setOf("ACTIVE", "PAUSED") to "COMPLETED"
            "CANCEL" -> setOf("DRAFT", "ACTIVE", "PAUSED") to "CANCELLED"
            else -> throw badRequest("Unknown action $action")
        }
        if (c.status !in from) throw badRequest("A ${c.status.lowercase()} campaign cannot be ${to.lowercase()}")
        if (to == "ACTIVE") {
            val fileStatus = jdbc.sql("SELECT status FROM package_file WHERE id = :f").param("f", c.fileId).query(String::class.java).single()
            if (fileStatus != "PUBLISHED") throw badRequest("The file is $fileStatus – it cannot be distributed")
        }
        jdbc.sql(
            """
            UPDATE campaign SET status = :s, updated_at = now(),
                   finished_at = CASE WHEN :s IN ('COMPLETED', 'CANCELLED') THEN now() ELSE finished_at END
            WHERE id = :id
            """,
        ).param("s", to).param("id", id).update()
        audit.write(u.id, null, "CAMPAIGN_${action.uppercase()}", "CAMPAIGN", id.toString(), mapOf("status" to c.status), mapOf("status" to to), ip = ip)
        return get(u, id)
    }

    /** Нова кампания само за терминалите с грешка (в същата кампания файлът не се предлага отново след FAIL). */
    @Transactional
    fun retryFailed(u: WebUser, id: Long, ip: String?): CampaignView {
        val c = base(id)
        val failed = jdbc.sql("SELECT t.sn FROM terminal_update tu JOIN terminal t ON t.id = tu.terminal_id WHERE tu.campaign_id = :c AND tu.state = 'FAIL' ORDER BY t.sn")
            .param("c", id).query(String::class.java).list()
        if (failed.isEmpty()) throw badRequest("No terminal failed in this campaign")
        var n = 1
        var name: String
        do {
            name = "${c.name.take(80)} – retry $n"
            n++
        } while (jdbc.sql("SELECT 1 FROM campaign WHERE lower(name) = lower(:n)").param("n", name).query(Int::class.java).optional().isPresent)
        return create(u, CampaignForm(name, c.fileId, CampaignTarget(sns = failed.toSet()), c.priority, null, "Retry of “${c.name}” for ${failed.size} failed terminal(s)", start = true), ip)
    }

    fun terminals(u: WebUser, id: Long, state: String?): List<CampaignTerminal> {
        val c = base(id)
        val rows = progressRows(u, c)
        return state?.trim()?.ifBlank { null }?.uppercase()?.let { s -> rows.filter { it.state == s } } ?: rows
    }

    // ---------- изчисляване ----------

    private class Base(
        val id: Long, val name: String, val fileId: Long, val app: String, val version: String, val fileEnv: String,
        val fileModels: List<String>, val target: CampaignTarget, val priority: Int, val startsAt: OffsetDateTime, val status: String,
        val notes: String?, val createdBy: String?, val createdAt: OffsetDateTime, val finishedAt: OffsetDateTime?,
    )

    private class Candidate(val id: Long, val sn: String, val model: String?, val environment: String)

    private fun base(id: Long): Base = jdbc.sql("$SELECT WHERE c.id = :id").param("id", id).query { rs, _ -> rs.toBase() }
        .optional().orElseThrow { notFound("Campaign not found") }

    private fun Base.toView(u: WebUser): CampaignView {
        val rows = progressRows(u, this)
        val counts = CampaignCounts(
            targeted = rows.count { it.state != "NOT_TARGETED" },
            waiting = rows.count { it.state == "WAITING" },
            upToDate = rows.count { it.state == "UP_TO_DATE" },
            offered = rows.count { it.state == "OFFERED" },
            downloaded = rows.count { it.state == "DOWNLOADED" },
            succeeded = rows.count { it.state == "SUCC" },
            failed = rows.count { it.state == "FAIL" },
        )
        return CampaignView(
            id, name, FileRef(fileId, app, version, fileEnv, fileModels), target, summary(target), priority, startsAt, status,
            notes, createdBy, createdAt, finishedAt, counts,
        )
    }

    /** Всеки терминал от групата (и всеки, на който вече е предложен файлът) със състоянието му в кампанията. */
    private fun progressRows(u: WebUser, c: Base): List<CampaignTerminal> {
        val params = mutableMapOf<String, Any>("c" to c.id)
        val target = targetSql(c.target, params)
        val compat = compatSql(c.fileEnv, c.fileModels, params)
        val scope = scopeSql(u, params)
        val col = VERSION_COLUMN.getValue(c.app)
        return jdbc.sql(
            """
            SELECT t.id, t.sn, t.model, o.name AS org, m.name AS merchant, v.$col AS reported, t.last_seen_at,
                   tu.state, tu.offered_at, tu.finished_at, tu.description
            FROM terminal t
                JOIN organization o ON o.id = t.organization_id
                LEFT JOIN location l ON l.id = t.location_id
                LEFT JOIN merchant m ON m.id = l.merchant_id
                LEFT JOIN processor_profile p ON p.id = t.processor_profile_id
                LEFT JOIN terminal_versions v ON v.terminal_id = t.id
                LEFT JOIN terminal_update tu ON tu.terminal_id = t.id AND tu.campaign_id = :c
            WHERE ((t.status = 'ACTIVE' AND $target AND $compat) OR tu.terminal_id IS NOT NULL) AND $scope
            ORDER BY t.sn
            """,
        ).params(params).query { rs, _ ->
            val state = rs.getString("state") ?: if (Versions.isNewer(c.version, rs.getString("reported"))) "WAITING" else "UP_TO_DATE"
            CampaignTerminal(
                rs.getLong("id"), rs.getString("sn"), rs.getString("model"), rs.getString("org"), rs.getString("merchant"),
                rs.getString("reported"), state, rs.getObject("offered_at", OffsetDateTime::class.java),
                rs.getObject("finished_at", OffsetDateTime::class.java), rs.getString("description"),
                rs.getObject("last_seen_at", OffsetDateTime::class.java),
            )
        }.list()
    }

    private fun matching(u: WebUser, t: CampaignTarget): List<Candidate> {
        val params = mutableMapOf<String, Any>()
        val target = targetSql(t, params)
        val scope = scopeSql(u, params)
        return jdbc.sql(
            """
            SELECT t.id, t.sn, t.model, t.environment FROM terminal t LEFT JOIN processor_profile p ON p.id = t.processor_profile_id
            WHERE t.status = 'ACTIVE' AND $target AND $scope ORDER BY t.sn
            """,
        ).params(params).query { rs, _ -> Candidate(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)) }.list()
    }

    private fun compatible(fileEnv: String, models: List<String>, env: String, model: String?) =
        (fileEnv == "PRODUCTION" || env == "DEVELOPMENT") && (models.isEmpty() || models.any { it.equals(model, ignoreCase = true) })

    /** Същото правило като CampaignTarget.matches, на SQL. */
    private fun targetSql(t: CampaignTarget, params: MutableMap<String, Any>): String {
        if (t.all) return "TRUE"
        if (t.organizationIds.isEmpty() && t.models.isEmpty() && t.processors.isEmpty() && t.sns.isEmpty()) return "FALSE"
        val parts = mutableListOf<String>()
        if (t.organizationIds.isNotEmpty()) { parts += "t.organization_id IN (:tOrgs)"; params["tOrgs"] = t.organizationIds }
        if (t.models.isNotEmpty()) { parts += "lower(t.model) IN (:tModels)"; params["tModels"] = t.models.map { it.lowercase() } }
        if (t.processors.isNotEmpty()) { parts += "upper(COALESCE(t.processor, p.processor)) IN (:tProcs)"; params["tProcs"] = t.processors.map { it.uppercase() } }
        if (t.sns.isNotEmpty()) { parts += "t.sn IN (:tSns)"; params["tSns"] = t.sns }
        return parts.joinToString(" AND ", "(", ")")
    }

    private fun compatSql(fileEnv: String, models: List<String>, params: MutableMap<String, Any>): String {
        val parts = mutableListOf<String>()
        if (fileEnv != "PRODUCTION") parts += "t.environment = 'DEVELOPMENT'"
        if (models.isNotEmpty()) { parts += "lower(t.model) IN (:fModels)"; params["fModels"] = models.map { it.lowercase() } }
        return if (parts.isEmpty()) "TRUE" else parts.joinToString(" AND ", "(", ")")
    }

    /** Служителите на Datecs виждат всички терминали; дистрибуторът – само своите. */
    private fun scopeSql(u: WebUser, params: MutableMap<String, Any>): String {
        if (u.organizationType == "DATECS") return "TRUE"
        params["scope"] = u.organizationId
        return "t.organization_id = :scope"
    }

    private fun normalize(t: CampaignTarget): CampaignTarget {
        val sns = t.sns.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
        if (sns.size > 20_000) throw badRequest("At most 20,000 serial numbers")
        val processors = t.processors.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
        if (processors.any { it !in setOf("TSYS", "FISERV") }) throw badRequest("Processor must be TSYS or FISERV")
        val models = t.models.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (t.organizationIds.isNotEmpty()) {
            val found = jdbc.sql("SELECT count(*) FROM organization WHERE id IN (:ids)").param("ids", t.organizationIds).query(Long::class.java).single()
            if (found.toInt() != t.organizationIds.size) throw badRequest("Unknown organization in the target")
        }
        val n = CampaignTarget(t.all, t.organizationIds, models, processors, sns)
        if (!n.all && n.organizationIds.isEmpty() && n.models.isEmpty() && n.processors.isEmpty() && n.sns.isEmpty()) {
            throw badRequest("Choose the terminals: all, or by organization, model, processor or serial numbers")
        }
        return n
    }

    private fun summary(t: CampaignTarget): String {
        if (t.all) return "All terminals"
        val parts = mutableListOf<String>()
        if (t.organizationIds.isNotEmpty()) {
            val names = jdbc.sql("SELECT name FROM organization WHERE id IN (:ids) ORDER BY name").param("ids", t.organizationIds).query(String::class.java).list()
            parts += "Organizations: ${names.joinToString()}"
        }
        if (t.models.isNotEmpty()) parts += "Models: ${t.models.joinToString()}"
        if (t.processors.isNotEmpty()) parts += "Processors: ${t.processors.joinToString()}"
        if (t.sns.isNotEmpty()) parts += if (t.sns.size <= 3) "SN: ${t.sns.joinToString()}" else "${t.sns.size} serial numbers"
        return parts.joinToString(" · ")
    }

    private fun ResultSet.toBase() = Base(
        getLong("id"), getString("name"), getLong("package_file_id"), getString("app_identifier"), getString("version"),
        getString("file_env"), Json.mapper.readValue(getString("file_models")), CampaignTarget.parse(getString("target_json")),
        getInt("priority"), getObject("starts_at", OffsetDateTime::class.java), getString("status"), getString("notes"),
        getString("created_by_name"), getObject("created_at", OffsetDateTime::class.java), getObject("finished_at", OffsetDateTime::class.java),
    )

    private companion object {
        val VERSION_COLUMN = mapOf(
            "APK" to "apk", "FR" to "firmware", "PINPAD" to "pinpad", "CEMV" to "cemv", "CLEMV" to "clemv", "CPAKEY" to "cpakey", "CLAKEY" to "clakey",
        )
        const val SELECT = """
            SELECT c.id, c.name, c.package_file_id, f.app_identifier, f.version, f.environment AS file_env, f.models::text AS file_models,
                   c.target::text AS target_json, c.priority, c.starts_at, c.status, c.notes, u.username AS created_by_name,
                   c.created_at, c.finished_at
            FROM campaign c JOIN package_file f ON f.id = c.package_file_id LEFT JOIN app_user u ON u.id = c.created_by
        """
    }
}

@RestController
@RequestMapping("/api")
class UpdatesController(
    private val files: FileService,
    private val campaigns: CampaignWebService,
    private val current: CurrentUser,
) {
    @GetMapping("/files")
    fun files(@RequestParam(required = false) app: String?, @RequestParam(required = false) status: String?) =
        current.require(Permission.UPDATES_VIEW).let { files.list(app, status) }

    @GetMapping("/files/{id}")
    fun file(@PathVariable id: Long) = current.require(Permission.UPDATES_VIEW).let { files.get(id) }

    @PostMapping("/files", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun upload(
        @RequestParam file: MultipartFile,
        @RequestParam appIdentifier: String,
        @RequestParam version: String,
        @RequestParam(required = false) environment: String?,
        @RequestParam(required = false) models: String?,
        @RequestParam(required = false) notes: String?,
        http: HttpServletRequest,
    ) = files.upload(current.require(Permission.UPDATES_MANAGE), file, appIdentifier, version, environment, models, notes, http.remoteAddr)

    @PostMapping("/files/{id}/publish")
    fun publish(@PathVariable id: Long, http: HttpServletRequest) = files.publish(current.require(Permission.UPDATES_MANAGE), id, http.remoteAddr)

    @PostMapping("/files/{id}/archive")
    fun archive(@PathVariable id: Long, http: HttpServletRequest) = files.archive(current.require(Permission.UPDATES_MANAGE), id, http.remoteAddr)

    /** За проверка от оператора (MD5/SHA-256). Терминалите свалят през токена в appDownURL. */
    @GetMapping("/files/{id}/content")
    fun content(@PathVariable id: Long): ResponseEntity<Resource> {
        current.require(Permission.UPDATES_MANAGE)
        val (f, resource) = files.content(id)
        val name = f.originalName ?: "${f.appIdentifier}-${f.version}"
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, Charsets.UTF_8).build().toString())
            .body(resource)
    }

    @GetMapping("/campaigns")
    fun campaigns() = campaigns.list(current.require(Permission.UPDATES_VIEW))

    @GetMapping("/campaigns/{id}")
    fun campaign(@PathVariable id: Long) = campaigns.get(current.require(Permission.UPDATES_VIEW), id)

    @GetMapping("/campaigns/{id}/terminals")
    fun campaignTerminals(@PathVariable id: Long, @RequestParam(required = false) state: String?) =
        campaigns.terminals(current.require(Permission.UPDATES_VIEW), id, state)

    @PostMapping("/campaigns/preview")
    fun preview(@RequestBody f: CampaignForm) = campaigns.preview(current.require(Permission.UPDATES_MANAGE), f.target, f.fileId)

    @PostMapping("/campaigns")
    fun create(@RequestBody f: CampaignForm, http: HttpServletRequest) =
        campaigns.create(current.require(Permission.UPDATES_MANAGE), f, http.remoteAddr)

    @PostMapping("/campaigns/{id}/action")
    fun action(@PathVariable id: Long, @RequestBody req: CampaignActionRequest, http: HttpServletRequest) =
        campaigns.action(current.require(Permission.UPDATES_MANAGE), id, req.action, http.remoteAddr)

    @PostMapping("/campaigns/{id}/retry-failed")
    fun retry(@PathVariable id: Long, http: HttpServletRequest) =
        campaigns.retryFailed(current.require(Permission.UPDATES_MANAGE), id, http.remoteAddr)
}
