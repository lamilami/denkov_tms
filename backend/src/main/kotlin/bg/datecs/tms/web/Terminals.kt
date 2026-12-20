package bg.datecs.tms.web

import bg.datecs.tms.applock.AppLockStatus
import bg.datecs.tms.applock.IssuedTemporaryPassword
import bg.datecs.tms.applock.TemporaryPasswordService
import bg.datecs.tms.audit.AuditWriter
import bg.datecs.tms.common.Json
import bg.datecs.tms.crypto.SecretCipher
import jakarta.servlet.http.HttpServletRequest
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
import java.sql.ResultSet
import java.time.OffsetDateTime

data class TerminalRow(
    val id: Long,
    val sn: String,
    val tid: String?,
    val mid: String?,
    val merchant: String?,
    val organization: String,
    val processor: String?,
    val model: String?,
    val status: String,
    val online: Boolean,
    val lastSeenAt: OffsetDateTime?,
    val apkVersion: String?,
    val firmwareVersion: String?,
    val environment: String,
)

data class TerminalFilter(
    val q: String? = null,
    val status: String? = null,
    val processor: String? = null,
    val organizationId: Long? = null,
    /** ONLINE или OFFLINE */
    val connectivity: String? = null,
    /** PRODUCTION или DEVELOPMENT */
    val environment: String? = null,
    /** Модел от каталога (без значение от главни/малки букви). */
    val model: String? = null,
)

data class MaskedSecret(val kind: String, val last4: String?, val updatedAt: OffsetDateTime)

data class HeartbeatRow(
    val receivedAt: OffsetDateTime,
    val battery: Int?,
    val charging: Boolean?,
    val commType: String?,
    val lastStan: String?,
    val lastTxnAt: OffsetDateTime?,
)

data class UpdateRow(
    val campaign: String,
    val appIdentifier: String,
    val version: String,
    val state: String,
    val offeredAt: OffsetDateTime,
    val finishedAt: OffsetDateTime?,
    val description: String?,
)

data class RklRow(val id: String, val status: String, val createdAt: OffsetDateTime, val reportedAt: OffsetDateTime?, val errorText: String?)

data class TerminalDetail(
    val id: Long,
    val sn: String,
    val tid: String?,
    val model: String?,
    val status: String,
    val online: Boolean,
    val lastSeenAt: OffsetDateTime?,
    val lastIp: String?,
    val heartbeatIntervalMin: Int,
    val organization: OrganizationRef,
    val merchant: Map<String, Any?>?,
    val processor: String?,
    val fiservProject: String?,
    val processorProfile: String?,
    val processorProfileId: Long?,
    val environment: String,
    val purchaseOrder: String?,
    val notes: String?,
    val locationId: Long?,
    /** Собствените стойности на терминала (без тайни). */
    val processorConfig: Map<String, Any?>,
    /** null = ролята не вижда тайни (Наблюдател). */
    val secrets: List<MaskedSecret>?,
    val versions: Map<String, Any?>,
    val heartbeats: List<HeartbeatRow>,
    val updates: List<UpdateRow>,
    val rkl: List<RklRow>,
    val appLock: AppLockStatus,
)

data class ReasonRequest(val reason: String = "")

@Service
class TerminalWebService(
    private val jdbc: JdbcClient,
    private val cipher: SecretCipher,
    private val audit: AuditWriter,
    private val tempPasswords: TemporaryPasswordService,
) {
    fun list(u: WebUser, f: TerminalFilter, page: Int, size: Int, sort: String?): Page<TerminalRow> {
        val where = mutableListOf("TRUE")
        val params = mutableMapOf<String, Any>()
        u.organizationScope?.let { where += "t.organization_id = :scope"; params["scope"] = it }
        f.organizationId?.let { where += "t.organization_id = :org"; params["org"] = it }
        f.q?.trim()?.ifBlank { null }?.let {
            where += "(t.sn ILIKE :q OR t.tid ILIKE :q OR m.mid ILIKE :q OR m.name ILIKE :q)"
            params["q"] = like(it)
        }
        f.status?.trim()?.ifBlank { null }?.let { where += "t.status = :status"; params["status"] = it.uppercase() }
        f.environment?.trim()?.ifBlank { null }?.let { where += "t.environment = :env"; params["env"] = it.uppercase() }
        f.model?.trim()?.ifBlank { null }?.let { where += "lower(t.model) = lower(:model)"; params["model"] = it }
        f.processor?.trim()?.ifBlank { null }?.let { where += "$PROCESSOR = :proc"; params["proc"] = it.uppercase() }
        when (f.connectivity?.uppercase()) {
            "ONLINE" -> where += ONLINE
            "OFFLINE" -> where += "NOT ($ONLINE)"
        }

        val (sortKey, dir) = (sort ?: "sn").split(",").let { it[0] to (it.getOrNull(1)?.lowercase() == "desc") }
        val column = SORTS[sortKey] ?: "t.sn"
        val order = "$column ${if (dir) "DESC" else "ASC"} NULLS LAST, t.id"

        val rows = jdbc.sql(
            """
            SELECT t.id, t.sn, t.tid, m.mid, m.name AS merchant, o.name AS org, $PROCESSOR AS processor, t.model, t.status,
                   $ONLINE AS online, t.last_seen_at, v.apk, v.firmware, t.environment, count(*) OVER () AS total
            $FROM
            WHERE ${where.joinToString(" AND ")}
            ORDER BY $order
            LIMIT :limit OFFSET :offset
            """,
        ).params(params).param("limit", size).param("offset", page * size).query { rs, _ ->
            rs.getLong("total") to TerminalRow(
                rs.getLong("id"), rs.getString("sn"), rs.getString("tid"), rs.getString("mid"), rs.getString("merchant"),
                rs.getString("org"), rs.getString("processor"), rs.getString("model"), rs.getString("status"),
                rs.getBoolean("online"), rs.getObject("last_seen_at", OffsetDateTime::class.java), rs.getString("apk"), rs.getString("firmware"),
                rs.getString("environment"),
            )
        }.list()
        return Page(rows.map { it.second }, rows.firstOrNull()?.first ?: 0, page, size)
    }

    @Transactional
    fun detail(u: WebUser, id: Long): TerminalDetail {
        val base = jdbc.sql(
            """
            SELECT t.id, t.sn, t.tid, t.model, t.status, $ONLINE AS online, t.last_seen_at, t.last_ip, t.heartbeat_interval_min,
                   t.organization_id, o.name AS org, o.type AS org_type, $PROCESSOR AS processor,
                   COALESCE(t.fiserv_project, p.fiserv_project) AS fiserv_project, p.name AS profile, t.processor_config::text AS config,
                   t.processor_profile_id, t.environment, t.purchase_order, t.notes, t.location_id,
                   m.id AS merchant_id, m.mid, m.name AS merchant, m.phone, m.mcc, l.name AS location, l.address, l.city, l.state, l.postal_code,
                   (SELECT count(*) FROM location lx WHERE lx.merchant_id = m.id) AS merchant_locations
            $FROM
            WHERE t.id = :id
            """,
        ).param("id", id).query { rs, _ -> rs.toBase() }.optional().orElseThrow { notFound("Terminal not found") }
        if (!u.canSee(base.orgId)) throw notFound("Terminal not found")

        val secrets = if (!u.has(Permission.SECRETS_LAST4)) null else
            jdbc.sql("SELECT kind, value_encrypted, updated_at FROM terminal_secret WHERE terminal_id = :t ORDER BY kind")
                .param("t", id).query { rs, _ ->
                    val plain = runCatching { cipher.decrypt(rs.getBytes(2)) }.getOrNull()
                    MaskedSecret(rs.getString(1), plain?.takeLast(4), rs.getObject(3, OffsetDateTime::class.java))
                }.list()

        val versions = jdbc.sql(
            "SELECT apk, app, firmware, android, pinpad, cemv, clemv, cpakey, clakey, updated_at FROM terminal_versions WHERE terminal_id = :t",
        ).param("t", id).query { rs, _ ->
            (1..rs.metaData.columnCount).associate { i -> rs.metaData.getColumnLabel(i).toCamel() to rs.getObject(i) }
        }.optional().orElse(emptyMap())

        val heartbeats = jdbc.sql(
            """
            SELECT received_at, battery, charging, comm_type, last_stan, last_txn_at FROM heartbeat
            WHERE terminal_id = :t ORDER BY received_at DESC LIMIT 50
            """,
        ).param("t", id).query { rs, _ ->
            HeartbeatRow(
                rs.getObject(1, OffsetDateTime::class.java), rs.getObject(2) as Int?, rs.getObject(3) as Boolean?,
                rs.getString(4), rs.getString(5), rs.getObject(6, OffsetDateTime::class.java),
            )
        }.list()

        val updates = jdbc.sql(
            """
            SELECT c.name, f.app_identifier, f.version, u.state, u.offered_at, u.finished_at, u.description
            FROM terminal_update u JOIN campaign c ON c.id = u.campaign_id JOIN package_file f ON f.id = c.package_file_id
            WHERE u.terminal_id = :t ORDER BY u.offered_at DESC LIMIT 50
            """,
        ).param("t", id).query { rs, _ ->
            UpdateRow(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getObject(5, OffsetDateTime::class.java), rs.getObject(6, OffsetDateTime::class.java), rs.getString(7),
            )
        }.list()

        val rkl = jdbc.sql(
            "SELECT id, status, created_at, reported_at, error_text FROM rkl_request WHERE terminal_id = :t ORDER BY created_at DESC LIMIT 20",
        ).param("t", id).query { rs, _ ->
            RklRow(rs.getString(1), rs.getString(2), rs.getObject(3, OffsetDateTime::class.java), rs.getObject(4, OffsetDateTime::class.java), rs.getString(5))
        }.list()

        return TerminalDetail(
            id = base.id, sn = base.sn, tid = base.tid, model = base.model, status = base.status, online = base.online,
            lastSeenAt = base.lastSeenAt, lastIp = base.lastIp, heartbeatIntervalMin = base.interval,
            organization = OrganizationRef(base.orgId, base.orgName, base.orgType),
            merchant = base.merchant, processor = base.processor, fiservProject = base.fiservProject,
            processorProfile = base.profile, processorProfileId = base.profileId, environment = base.environment,
            purchaseOrder = base.purchaseOrder, notes = base.notes, locationId = base.locationId,
            processorConfig = Json.toMap(base.config),
            secrets = secrets, versions = versions, heartbeats = heartbeats, updates = updates, rkl = rkl,
            appLock = tempPasswords.status(id),
        )
    }

    @Transactional
    fun setBlocked(u: WebUser, id: Long, blocked: Boolean, reason: String, ip: String?): TerminalDetail {
        if (reason.isBlank()) throw badRequest("Reason is required")
        val (orgId, status) = jdbc.sql("SELECT organization_id, status FROM terminal WHERE id = :id FOR UPDATE").param("id", id)
            .query { rs, _ -> rs.getLong(1) to rs.getString(2) }.optional().orElseThrow { notFound("Terminal not found") }
        if (!u.canSee(orgId)) throw notFound("Terminal not found")
        // Блокира се само терминал при мърчант; складовите статуси се сменят с действията по жизнения цикъл.
        if (status != "ACTIVE" && status != "BLOCKED") throw badRequest("Only an active or blocked terminal can be blocked or unblocked")
        val target = if (blocked) "BLOCKED" else "ACTIVE"
        if (status != target) {
            jdbc.sql("UPDATE terminal SET status = :s, updated_at = now() WHERE id = :id").param("s", target).param("id", id).update()
            audit.write(
                u.id, orgId, if (blocked) "TERMINAL_BLOCK" else "TERMINAL_UNBLOCK", "TERMINAL", id.toString(),
                mapOf("status" to status), mapOf("status" to target), reason.trim(), ip,
            )
        }
        return detail(u, id)
    }

    fun issueTemporaryPassword(u: WebUser, id: Long, reason: String, ip: String?): IssuedTemporaryPassword {
        val orgId = jdbc.sql("SELECT organization_id FROM terminal WHERE id = :id").param("id", id)
            .query(Long::class.java).optional().orElseThrow { notFound("Terminal not found") }
        if (!u.canSee(orgId)) throw notFound("Terminal not found")
        if (reason.isBlank()) throw badRequest("Reason is required")
        return tempPasswords.issue(id, u.id, reason, ip)
    }

    private class Base(
        val id: Long, val sn: String, val tid: String?, val model: String?, val status: String, val online: Boolean,
        val lastSeenAt: OffsetDateTime?, val lastIp: String?, val interval: Int, val orgId: Long, val orgName: String,
        val orgType: String, val processor: String?, val fiservProject: String?, val profile: String?, val config: String?,
        val merchant: Map<String, Any?>?, val profileId: Long?, val environment: String, val purchaseOrder: String?,
        val notes: String?, val locationId: Long?,
    )

    private fun ResultSet.toBase() = Base(
        getLong("id"), getString("sn"), getString("tid"), getString("model"), getString("status"), getBoolean("online"),
        getObject("last_seen_at", OffsetDateTime::class.java), getString("last_ip"), getInt("heartbeat_interval_min"),
        getLong("organization_id"), getString("org"), getString("org_type"), getString("processor"), getString("fiserv_project"),
        getString("profile"), getString("config"),
        getString("mid")?.let {
            mapOf(
                "id" to getLong("merchant_id"), "mid" to it, "name" to getString("merchant"), "phone" to getString("phone"), "mcc" to getString("mcc"),
                "location" to getString("location"), "address" to getString("address"), "city" to getString("city"),
                "state" to getString("state"), "postalCode" to getString("postal_code"), "locationCount" to getInt("merchant_locations"),
            )
        },
        getObject("processor_profile_id") as Long?, getString("environment"), getString("purchase_order"), getString("notes"),
        getObject("location_id") as Long?,
    )

    private fun String.toCamel() = split('_').mapIndexed { i, s -> if (i == 0) s else s.replaceFirstChar(Char::uppercase) }.joinToString("")

    private companion object {
        const val PROCESSOR = "COALESCE(t.processor, p.processor)"

        /** Онлайн = heartbeat или заявка в последните 3 интервала (заданието, F5). */
        const val ONLINE = "COALESCE(t.last_seen_at > now() - make_interval(mins => 3 * t.heartbeat_interval_min), FALSE)"

        const val FROM = """
            FROM terminal t
                JOIN organization o ON o.id = t.organization_id
                LEFT JOIN location l ON l.id = t.location_id
                LEFT JOIN merchant m ON m.id = l.merchant_id
                LEFT JOIN processor_profile p ON p.id = t.processor_profile_id
                LEFT JOIN terminal_versions v ON v.terminal_id = t.id
        """

        val SORTS = mapOf(
            "sn" to "t.sn", "tid" to "t.tid", "mid" to "m.mid", "merchant" to "m.name", "organization" to "o.name",
            "processor" to PROCESSOR, "model" to "t.model", "status" to "t.status", "lastSeenAt" to "t.last_seen_at",
            "apkVersion" to "v.apk", "firmwareVersion" to "v.firmware",
        )
    }
}

@RestController
@RequestMapping("/api/terminals")
class TerminalController(private val terminals: TerminalWebService, private val current: CurrentUser) {

    @GetMapping
    fun list(
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) processor: String?,
        @RequestParam(required = false) organizationId: Long?,
        @RequestParam(required = false) connectivity: String?,
        @RequestParam(required = false) environment: String?,
        @RequestParam(required = false) model: String?,
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) sort: String?,
    ): Page<TerminalRow> {
        val u = current.require(Permission.TERMINALS_VIEW)
        return terminals.list(
            u, TerminalFilter(q, status, processor, organizationId, connectivity, environment, model), (page ?: 0).coerceAtLeast(0), pageSize(size), sort,
        )
    }

    @GetMapping("/{id}")
    fun detail(@PathVariable id: Long) = terminals.detail(current.require(Permission.TERMINALS_VIEW), id)

    @PostMapping("/{id}/block")
    fun block(@PathVariable id: Long, @RequestBody req: ReasonRequest, http: HttpServletRequest) =
        terminals.setBlocked(current.require(Permission.TERMINAL_BLOCK), id, true, req.reason, http.remoteAddr)

    @PostMapping("/{id}/unblock")
    fun unblock(@PathVariable id: Long, @RequestBody req: ReasonRequest, http: HttpServletRequest) =
        terminals.setBlocked(current.require(Permission.TERMINAL_BLOCK), id, false, req.reason, http.remoteAddr)

    /** Паролата се показва веднъж и не се пази (tms-app-lock-backend-spec.md, раздел 5). */
    @PostMapping("/{id}/app-lock/temporary-password")
    fun temporaryPassword(@PathVariable id: Long, @RequestBody req: ReasonRequest, http: HttpServletRequest) =
        terminals.issueTemporaryPassword(current.require(Permission.APP_LOCK_TEMP_PASSWORD), id, req.reason, http.remoteAddr)
}
