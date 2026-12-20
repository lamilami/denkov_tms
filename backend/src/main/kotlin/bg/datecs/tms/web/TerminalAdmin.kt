package bg.datecs.tms.web

import bg.datecs.tms.audit.AuditWriter
import bg.datecs.tms.common.Json
import bg.datecs.tms.crypto.SecretCipher
import bg.datecs.tms.pos.SecretKind
import bg.datecs.tms.rkl.RklRepository
import bg.datecs.tms.terminal.TerminalStatus
import jakarta.servlet.http.HttpServletRequest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.sql.Types
import java.time.OffsetDateTime

/**
 * Нов терминал или промяна. null = без промяна; празен текст = изтриване на стойността.
 * processorProfileId = 0 премахва профила.
 */
data class TerminalForm(
    val sn: String? = null,
    val organizationId: Long? = null,
    val model: String? = null,
    val environment: String? = null,
    val purchaseOrder: String? = null,
    val notes: String? = null,
    val tid: String? = null,
    val processor: String? = null,
    val fiservProject: String? = null,
    val processorProfileId: Long? = null,
    val processorConfig: Map<String, Any?>? = null,
    val heartbeatIntervalMin: Int? = null,
)

data class SecretRequest(val value: String = "")

/**
 * Действия по жизнения цикъл. Всяко изисква причина и е разрешено само от определени статуси –
 * без свободна смяна на статус.
 */
enum class LifecycleAction(val from: Set<TerminalStatus>, val to: TerminalStatus) {
    SEND_TO_REPAIR(setOf(TerminalStatus.IN_STOCK), TerminalStatus.IN_REPAIR),
    REPAIRED(setOf(TerminalStatus.IN_REPAIR), TerminalStatus.IN_STOCK),
    MARK_DAMAGED(setOf(TerminalStatus.IN_STOCK, TerminalStatus.IN_REPAIR), TerminalStatus.DAMAGED),
    RESTORE(setOf(TerminalStatus.DAMAGED), TerminalStatus.IN_STOCK),
    /** От мърчанта обратно в склада: махат се мърчантът, TID, собствените полета, тайните и App Lock паролата. */
    RETURN_TO_STOCK(setOf(TerminalStatus.ACTIVE, TerminalStatus.BLOCKED), TerminalStatus.IN_STOCK),
    /** Окончателно. Активен терминал първо се връща в склада. */
    RETIRE(setOf(TerminalStatus.IN_STOCK, TerminalStatus.IN_REPAIR, TerminalStatus.DAMAGED), TerminalStatus.RETIRED),
}

data class LifecycleRequest(val action: LifecycleAction? = null, val reason: String = "")

data class SwapRequest(
    val replacementId: Long? = null,
    /** IN_REPAIR или DAMAGED – къде отива старото устройство. */
    val oldDeviceStatus: TerminalStatus = TerminalStatus.IN_REPAIR,
    val reason: String = "",
    /** Нова заявка за дистанционно зареждане на ключове за новото устройство. */
    val requestRkl: Boolean = false,
)

data class SwapCandidate(val id: Long, val sn: String, val model: String?, val environment: String, val purchaseOrder: String?)

@Service
class TerminalAdminService(
    private val jdbc: JdbcClient,
    private val audit: AuditWriter,
    private val cipher: SecretCipher,
    private val profiles: ProfileService,
    private val rkl: RklRepository,
    private val terminals: TerminalWebService,
    private val models: ModelService,
) {
    private data class Row(
        val id: Long,
        val sn: String,
        val orgId: Long,
        val locationId: Long?,
        val status: TerminalStatus,
        val model: String?,
        val environment: String,
        val purchaseOrder: String?,
        val notes: String?,
        val tid: String?,
        val processor: String?,
        val fiservProject: String?,
        val profileId: Long?,
        val config: Map<String, Any?>,
        val heartbeat: Int,
    ) {
        fun snapshot() = mapOf(
            "sn" to sn, "organizationId" to orgId, "status" to status.name, "model" to model, "environment" to environment,
            "purchaseOrder" to purchaseOrder, "notes" to notes, "tid" to tid, "processor" to processor,
            "fiservProject" to fiservProject, "processorProfileId" to profileId, "processorConfig" to config,
            "heartbeatIntervalMin" to heartbeat,
        )
    }

    // ---------- нов терминал ----------

    // Публичните методи с @Transactional са за Web; *Core методите вършат работата в транзакцията на извикващия
    // (CSV импортът ги вика ред по ред в своята транзакция).

    /** Нов терминал влиза в склада (IN_STOCK). Към мърчант се свързва от страницата на мърчанта. */
    @Transactional
    fun create(u: WebUser, f: TerminalForm, ip: String?): TerminalDetail = terminals.detail(u, createCore(u, f, ip))

    @Transactional
    fun update(u: WebUser, id: Long, f: TerminalForm, ip: String?): TerminalDetail {
        updateCore(u, id, f, ip)
        return terminals.detail(u, id)
    }

    @Transactional
    fun setSecret(u: WebUser, id: Long, kind: String, value: String, ip: String?): TerminalDetail {
        setSecretCore(u, id, kind, value, ip)
        return terminals.detail(u, id)
    }

    fun createCore(u: WebUser, f: TerminalForm, ip: String?): Long {
        val sn = f.sn?.trim().orEmpty()
        if (!SN.matches(sn)) throw badRequest("Serial number: 4–32 letters, digits or '-'")
        val exists = jdbc.sql("SELECT 1 FROM terminal WHERE upper(sn) = upper(:sn)").param("sn", sn).query(Int::class.java).optional().isPresent
        if (exists) throw badRequest("A terminal with serial number $sn already exists")
        val orgId = f.organizationId ?: u.organizationId
        if (!u.canSee(orgId)) throw forbidden("You can only add terminals to your organization")
        jdbc.sql("SELECT 1 FROM organization WHERE id = :id").param("id", orgId).query(Int::class.java).optional()
            .orElseThrow { badRequest("Unknown organization") }

        val id = jdbc.sql(
            """
            INSERT INTO terminal (sn, organization_id, model, environment, purchase_order, notes, status)
            VALUES (:sn, :o, :model, :env, :po, :notes, 'IN_STOCK') RETURNING id
            """,
        ).param("sn", sn).param("o", orgId)
            .param("model", models.canonical(f.model, forNew = true), Types.VARCHAR)
            .param("env", environment(f.environment) ?: "PRODUCTION")
            .param("po", text(f.purchaseOrder, null, 64), Types.VARCHAR)
            .param("notes", text(f.notes, null, 2000), Types.VARCHAR)
            .query(Long::class.java).single()
        // Останалото (TID, процесор, профил, полета) – със същите проверки като при редакция.
        val hasMore = listOf(f.tid, f.processor, f.fiservProject, f.processorProfileId, f.processorConfig, f.heartbeatIntervalMin).any { it != null }
        if (hasMore) applyUpdate(u, reload(id), f.copy(sn = null, organizationId = null, model = null, environment = null, purchaseOrder = null, notes = null))
        audit.write(u.id, orgId, "TERMINAL_CREATE", "TERMINAL", id.toString(), newValue = reload(id).snapshot(), ip = ip)
        return id
    }

    // ---------- редакция ----------

    fun updateCore(u: WebUser, id: Long, f: TerminalForm, ip: String?) {
        val before = load(u, id)
        if (f.sn != null && f.sn.trim() != before.sn) throw badRequest("The serial number cannot change – it identifies the device")
        if (before.status == TerminalStatus.RETIRED) throw badRequest("A retired terminal cannot be changed")
        applyUpdate(u, before, f)
        val after = reload(id)
        audit.write(u.id, after.orgId, "TERMINAL_UPDATE", "TERMINAL", id.toString(), before.snapshot(), after.snapshot(), ip = ip)
    }

    private fun applyUpdate(u: WebUser, before: Row, f: TerminalForm) {
        // Организация: само Администратор, само за терминал в склада без мърчант (напр. доставка на дистрибутор).
        var orgId = before.orgId
        if (f.organizationId != null && f.organizationId != before.orgId) {
            if (!u.isAdmin) throw forbidden("Only an administrator can move a terminal to another organization")
            if (before.locationId != null || before.status.name !in TerminalStatus.WAREHOUSE + TerminalStatus.DAMAGED.name) {
                throw badRequest("Only a terminal in stock, without a merchant, can move to another organization")
            }
            jdbc.sql("SELECT 1 FROM organization WHERE id = :id").param("id", f.organizationId).query(Int::class.java).optional()
                .orElseThrow { badRequest("Unknown organization") }
            orgId = f.organizationId
        }

        val tid = text(f.tid, before.tid, 16)
        if (tid != null && !TID.matches(tid)) throw badRequest("TID: up to 16 letters or digits")
        if (tid != null && tid != before.tid && before.locationId != null) uniqueTid(before.id, before.locationId, tid)

        var processor = if (f.processor != null) f.processor.trim().uppercase().ifEmpty { null } else before.processor
        if (processor != null && processor !in PROCESSORS) throw badRequest("Processor must be TSYS or FISERV")

        val profileId = when (f.processorProfileId) {
            null -> before.profileId
            0L -> null
            else -> f.processorProfileId
        }
        var profileProject: String? = null
        if (profileId != null) {
            val p = jdbc.sql("SELECT processor, fiserv_project, organization_id FROM processor_profile WHERE id = :id").param("id", profileId)
                .query { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getObject(3) as Long?) }
                .optional().orElseThrow { badRequest("Unknown processor profile") }
            if (p.third != null && p.third != orgId) throw badRequest("The profile belongs to another organization")
            if (processor == null) processor = p.first
            if (p.first != processor) throw badRequest("The profile is for ${p.first}, the terminal for $processor")
            profileProject = p.second
        }

        val project = when {
            processor == "FISERV" -> {
                val v = if (f.fiservProject != null) f.fiservProject.trim().uppercase().ifEmpty { null } else before.fiservProject
                val effective = v ?: profileProject
                if (effective == null || effective !in FISERV_PROJECTS) throw badRequest("Fiserv project must be one of $FISERV_PROJECTS")
                v
            }
            f.fiservProject != null && f.fiservProject.isNotBlank() -> throw badRequest("Only Fiserv terminals have a project")
            else -> null
        }

        // Модел от каталога. Неактивен модел остава на терминала, но не може да се избере наново.
        val model = when {
            f.model == null -> before.model
            f.model.isBlank() -> null
            f.model.trim().equals(before.model, ignoreCase = true) -> before.model
            else -> models.canonical(f.model, forNew = true)
        }

        val config = if (f.processorConfig != null) profiles.validateConfig(f.processorConfig) else before.config
        val heartbeat = f.heartbeatIntervalMin ?: before.heartbeat
        if (heartbeat !in 1..1440) throw badRequest("Heartbeat interval must be 1–1440 minutes")

        jdbc.sql(
            """
            UPDATE terminal SET organization_id = :o, model = :model, environment = :env, purchase_order = :po, notes = :notes,
                   tid = :tid, processor = :proc, fiserv_project = :proj, processor_profile_id = :prof,
                   processor_config = CAST(:cfg AS jsonb), heartbeat_interval_min = :hb, updated_at = now()
            WHERE id = :id
            """,
        ).param("id", before.id).param("o", orgId)
            .param("model", model, Types.VARCHAR)
            .param("env", environment(f.environment) ?: before.environment)
            .param("po", text(f.purchaseOrder, before.purchaseOrder, 64), Types.VARCHAR)
            .param("notes", text(f.notes, before.notes, 2000), Types.VARCHAR)
            .param("tid", tid, Types.VARCHAR).param("proc", processor, Types.VARCHAR).param("proj", project, Types.VARCHAR)
            .param("prof", profileId, Types.BIGINT).param("cfg", Json.write(config)).param("hb", heartbeat)
            .update()
    }

    // ---------- тайни (само запис) ----------

    fun setSecretCore(u: WebUser, id: Long, kind: String, value: String, ip: String?) {
        val t = load(u, id)
        val k = SecretKind.of(kind.uppercase()) ?: throw badRequest("Unknown secret $kind")
        val v = value.trim()
        if (v.isEmpty() || v.length > 256) throw badRequest("The value must be 1–256 characters")
        if (t.status == TerminalStatus.RETIRED) throw badRequest("A retired terminal cannot be changed")
        jdbc.sql(
            """
            INSERT INTO terminal_secret (terminal_id, kind, value_encrypted, updated_at) VALUES (:t, :k, :v, now())
            ON CONFLICT (terminal_id, kind) DO UPDATE SET value_encrypted = EXCLUDED.value_encrypted, updated_at = now()
            """,
        ).param("t", id).param("k", k.name).param("v", cipher.encrypt(v)).update()
        audit.write(u.id, t.orgId, "TERMINAL_SECRET_SET", "TERMINAL", id.toString(), newValue = mapOf("sn" to t.sn, "kind" to k.name), ip = ip)
    }

    @Transactional
    fun clearSecret(u: WebUser, id: Long, kind: String, ip: String?): TerminalDetail {
        val t = load(u, id)
        val k = SecretKind.of(kind.uppercase()) ?: throw badRequest("Unknown secret $kind")
        val n = jdbc.sql("DELETE FROM terminal_secret WHERE terminal_id = :t AND kind = :k").param("t", id).param("k", k.name).update()
        if (n > 0) audit.write(u.id, t.orgId, "TERMINAL_SECRET_CLEAR", "TERMINAL", id.toString(), oldValue = mapOf("sn" to t.sn, "kind" to k.name), ip = ip)
        return terminals.detail(u, id)
    }

    // ---------- жизнен цикъл ----------

    @Transactional
    fun lifecycle(u: WebUser, id: Long, req: LifecycleRequest, ip: String?): TerminalDetail {
        val action = req.action ?: throw badRequest("Action is required")
        val reason = reason(req.reason)
        val t = load(u, id)
        if (t.status !in action.from) {
            throw badRequest("${action.name} is not possible for a terminal in status ${t.status} (allowed from ${action.from.joinToString()})")
        }
        if (action == LifecycleAction.RETURN_TO_STOCK) clearMerchantData(id)
        jdbc.sql("UPDATE terminal SET status = :s, updated_at = now() WHERE id = :id").param("s", action.to.name).param("id", id).update()
        audit.write(
            u.id, t.orgId, "TERMINAL_${action.name}", "TERMINAL", id.toString(),
            mapOf("sn" to t.sn, "status" to t.status.name, "tid" to t.tid, "locationId" to t.locationId),
            mapOf("sn" to t.sn, "status" to action.to.name), reason, ip,
        )
        return terminals.detail(u, id)
    }

    /** Мърчантът, TID, собствените полета, тайните и App Lock паролата принадлежат на мърчанта, не на устройството. */
    private fun clearMerchantData(id: Long) {
        jdbc.sql("UPDATE terminal SET location_id = NULL, tid = NULL, processor_config = '{}'::jsonb WHERE id = :id").param("id", id).update()
        jdbc.sql("DELETE FROM terminal_secret WHERE terminal_id = :id").param("id", id).update()
        jdbc.sql("DELETE FROM app_lock WHERE terminal_id = :id").param("id", id).update()
    }

    // ---------- подмяна на устройство ----------

    fun swapCandidates(u: WebUser, id: Long, q: String?): List<SwapCandidate> {
        val t = load(u, id)
        val params = mutableMapOf<String, Any>("org" to t.orgId, "id" to id)
        val search = q?.trim()?.ifBlank { null }?.let { params["q"] = like(it); "AND (sn ILIKE :q OR purchase_order ILIKE :q)" } ?: ""
        return jdbc.sql(
            """
            SELECT id, sn, model, environment, purchase_order FROM terminal
            WHERE organization_id = :org AND status = 'IN_STOCK' AND location_id IS NULL AND id <> :id $search
            ORDER BY (model IS NOT DISTINCT FROM (SELECT model FROM terminal WHERE id = :id)) DESC, sn LIMIT 100
            """,
        ).params(params).query { rs, _ -> SwapCandidate(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)) }.list()
    }

    /**
     * Повреденото устройство се заменя с терминал от склада: новият поема мърчанта, TID, процесора, профила,
     * собствените полета, тайните и App Lock паролата. Старият отива в ремонт или брак без данни на мърчанта.
     */
    @Transactional
    fun swap(u: WebUser, id: Long, req: SwapRequest, ip: String?): TerminalDetail {
        val reason = reason(req.reason)
        val old = load(u, id)
        if (old.status != TerminalStatus.ACTIVE && old.status != TerminalStatus.BLOCKED || old.locationId == null) {
            throw badRequest("Only a terminal at a merchant (active or blocked) can be replaced")
        }
        if (req.oldDeviceStatus != TerminalStatus.IN_REPAIR && req.oldDeviceStatus != TerminalStatus.DAMAGED) {
            throw badRequest("The old device goes to IN_REPAIR or DAMAGED")
        }
        val newId = req.replacementId ?: throw badRequest("Choose the replacement terminal")
        val repl = row(newId, lock = true) ?: throw badRequest("Unknown replacement terminal")
        if (repl.orgId != old.orgId) throw badRequest("The replacement belongs to another organization")
        if (repl.status != TerminalStatus.IN_STOCK || repl.locationId != null) throw badRequest("The replacement ${repl.sn} is not in stock")

        jdbc.sql(
            """
            UPDATE terminal n SET location_id = o.location_id, tid = o.tid, processor = o.processor, fiserv_project = o.fiserv_project,
                   processor_profile_id = o.processor_profile_id, processor_config = o.processor_config,
                   heartbeat_interval_min = o.heartbeat_interval_min, status = o.status, updated_at = now()
            FROM terminal o WHERE n.id = :new AND o.id = :old
            """,
        ).param("new", newId).param("old", id).update()
        jdbc.sql("DELETE FROM terminal_secret WHERE terminal_id = :new").param("new", newId).update()
        jdbc.sql("UPDATE terminal_secret SET terminal_id = :new WHERE terminal_id = :old").param("new", newId).param("old", id).update()
        jdbc.sql("DELETE FROM app_lock WHERE terminal_id = :new").param("new", newId).update()
        jdbc.sql("UPDATE app_lock SET terminal_id = :new WHERE terminal_id = :old").param("new", newId).param("old", id).update()
        jdbc.sql(
            """
            UPDATE terminal SET location_id = NULL, tid = NULL, processor_config = '{}'::jsonb, status = :s, updated_at = now()
            WHERE id = :old
            """,
        ).param("s", req.oldDeviceStatus.name).param("old", id).update()
        val rklId = if (req.requestRkl) rkl.create(newId, u.id) else null

        audit.write(
            u.id, old.orgId, "TERMINAL_SWAP", "TERMINAL", id.toString(),
            mapOf("sn" to old.sn, "status" to old.status.name, "tid" to old.tid, "locationId" to old.locationId),
            mapOf("sn" to old.sn, "status" to req.oldDeviceStatus.name, "replacedBy" to repl.sn), reason, ip,
        )
        audit.write(
            u.id, old.orgId, "TERMINAL_SWAP", "TERMINAL", newId.toString(),
            mapOf("sn" to repl.sn, "status" to repl.status.name),
            mapOf("sn" to repl.sn, "status" to old.status.name, "replaces" to old.sn, "tid" to old.tid, "locationId" to old.locationId, "rklRequestId" to rklId),
            reason, ip,
        )
        return terminals.detail(u, newId)
    }

    // ---------- история ----------

    fun history(u: WebUser, id: Long): List<AuditRow> {
        load(u, id)
        return jdbc.sql(
            """
            SELECT a.id, a.at, u.username, o.name AS org, a.action, a.entity_type, a.entity_id,
                   a.old_value::text AS old_value, a.new_value::text AS new_value, a.reason, a.source_ip
            FROM audit_log a LEFT JOIN app_user u ON u.id = a.user_id LEFT JOIN organization o ON o.id = a.organization_id
            WHERE a.entity_type = 'TERMINAL' AND a.entity_id = :id
            ORDER BY a.at DESC, a.id DESC LIMIT 200
            """,
        ).param("id", id.toString()).query { rs, _ ->
            AuditRow(
                rs.getLong("id"), rs.getObject("at", OffsetDateTime::class.java), rs.getString("username"), rs.getString("org"),
                rs.getString("action"), rs.getString("entity_type"), rs.getString("entity_id"),
                rs.getString("old_value")?.let(Json.mapper::readTree), rs.getString("new_value")?.let(Json.mapper::readTree),
                rs.getString("reason"), rs.getString("source_ip"),
            )
        }.list()
    }

    // ---------- помощни ----------

    private fun load(u: WebUser, id: Long): Row {
        val r = row(id, lock = true) ?: throw notFound("Terminal not found")
        if (!u.canSee(r.orgId)) throw notFound("Terminal not found")
        return r
    }

    private fun row(id: Long, lock: Boolean = false): Row? = jdbc.sql(
        """
        SELECT id, sn, organization_id, location_id, status, model, environment, purchase_order, notes, tid, processor,
               fiserv_project, processor_profile_id, processor_config::text AS cfg, heartbeat_interval_min
        FROM terminal WHERE id = :id
        """ + if (lock) " FOR UPDATE" else "",
    ).param("id", id).query { rs, _ ->
        Row(
            rs.getLong("id"), rs.getString("sn"), rs.getLong("organization_id"), rs.getObject("location_id") as Long?,
            TerminalStatus.valueOf(rs.getString("status")), rs.getString("model"), rs.getString("environment"),
            rs.getString("purchase_order"), rs.getString("notes"), rs.getString("tid"), rs.getString("processor"),
            rs.getString("fiserv_project"), rs.getObject("processor_profile_id") as Long?, Json.toMap(rs.getString("cfg")),
            rs.getInt("heartbeat_interval_min"),
        )
    }.optional().orElse(null)

    private fun reload(id: Long): Row = row(id, lock = false)!!

    /** TID е уникален в рамките на мърчанта. */
    private fun uniqueTid(id: Long, locationId: Long, tid: String) {
        val clash = jdbc.sql(
            """
            SELECT t.sn FROM terminal t JOIN location l ON l.id = t.location_id
            WHERE l.merchant_id = (SELECT merchant_id FROM location WHERE id = :loc) AND t.tid = :tid AND t.id <> :id
            LIMIT 1
            """,
        ).param("loc", locationId).param("tid", tid).param("id", id).query(String::class.java).optional().orElse(null)
        if (clash != null) throw badRequest("TID $tid is already used by terminal $clash of the same merchant")
    }

    private fun environment(v: String?): String? {
        val e = v?.trim()?.uppercase()?.ifEmpty { null } ?: return null
        if (e !in ENVIRONMENTS) throw badRequest("Environment must be PRODUCTION or DEVELOPMENT")
        return e
    }

    private fun reason(r: String): String {
        val v = r.trim()
        if (v.isEmpty()) throw badRequest("Reason is required")
        if (v.length > 500) throw badRequest("Reason is too long")
        return v
    }

    private fun text(new: String?, old: String?, max: Int): String? {
        val v = if (new != null) new.trim().ifEmpty { null } else old
        if (v != null && v.length > max) throw badRequest("Value '${v.take(20)}…' is longer than $max characters")
        return v
    }

    private companion object {
        val SN = Regex("^[A-Za-z0-9-]{4,32}$")
        val TID = Regex("^[A-Za-z0-9]{1,16}$")
        val PROCESSORS = setOf("TSYS", "FISERV")
        val ENVIRONMENTS = setOf("PRODUCTION", "DEVELOPMENT")
    }
}

@RestController
@RequestMapping("/api/terminals")
class TerminalAdminController(private val admin: TerminalAdminService, private val current: CurrentUser) {

    @PostMapping
    fun create(@RequestBody f: TerminalForm, http: HttpServletRequest) =
        admin.create(current.require(Permission.TERMINALS_MANAGE), f, http.remoteAddr)

    @PatchMapping("/{id}")
    fun update(@PathVariable id: Long, @RequestBody f: TerminalForm, http: HttpServletRequest) =
        admin.update(current.require(Permission.TERMINALS_MANAGE), id, f, http.remoteAddr)

    @PutMapping("/{id}/secrets/{kind}")
    fun setSecret(@PathVariable id: Long, @PathVariable kind: String, @RequestBody req: SecretRequest, http: HttpServletRequest) =
        admin.setSecret(current.require(Permission.SECRETS_MANAGE), id, kind, req.value, http.remoteAddr)

    @DeleteMapping("/{id}/secrets/{kind}")
    fun clearSecret(@PathVariable id: Long, @PathVariable kind: String, http: HttpServletRequest) =
        admin.clearSecret(current.require(Permission.SECRETS_MANAGE), id, kind, http.remoteAddr)

    @PostMapping("/{id}/lifecycle")
    fun lifecycle(@PathVariable id: Long, @RequestBody req: LifecycleRequest, http: HttpServletRequest) =
        admin.lifecycle(current.require(Permission.TERMINALS_MANAGE), id, req, http.remoteAddr)

    @GetMapping("/{id}/swap-candidates")
    fun swapCandidates(@PathVariable id: Long, @RequestParam(required = false) q: String?) =
        admin.swapCandidates(current.require(Permission.TERMINAL_SWAP), id, q)

    @PostMapping("/{id}/swap")
    fun swap(@PathVariable id: Long, @RequestBody req: SwapRequest, http: HttpServletRequest) =
        admin.swap(current.require(Permission.TERMINAL_SWAP), id, req, http.remoteAddr)

    @GetMapping("/{id}/history")
    fun history(@PathVariable id: Long) = admin.history(current.require(Permission.TERMINALS_VIEW), id)
}
