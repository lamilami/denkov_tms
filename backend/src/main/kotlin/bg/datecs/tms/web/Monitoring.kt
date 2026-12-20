package bg.datecs.tms.web

import bg.datecs.tms.common.Csv
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

data class Count(val label: String, val count: Int)

/** Таблото (F8): парк, онлайн/офлайн, без връзка, версии, обновявания, RKL, App Lock, нови тази седмица. */
data class MonitoringSummary(
    val total: Int,
    val byStatus: Map<String, Int>,
    val online: Int,
    val offline: Int,
    val neverSeen: Int,
    val noContact24h: Int,
    val noContact7d: Int,
    val lowBattery: Int,
    val apkVersions: List<Count>,
    val firmwareVersions: List<Count>,
    val updatesSucceeded7d: Int,
    val updatesFailed7d: Int,
    val updatesInProgress: Int,
    val activeCampaigns: Int,
    val rklPending: Int,
    val rklFailed30d: Int,
    val appLockTemporary: Int,
    val newTerminalsThisWeek: Int,
    val newTerminalsLastWeek: Int,
    val newMerchantsThisWeek: Int,
    val newMerchantsLastWeek: Int,
    val generatedAt: OffsetDateTime,
)

/** Терминал при мърчант с последния му heartbeat. */
data class FleetRow(
    val id: Long,
    val sn: String,
    val tid: String?,
    val organization: String,
    val merchant: String?,
    val status: String,
    val online: Boolean,
    val lastSeenAt: OffsetDateTime?,
    val heartbeatAt: OffsetDateTime?,
    val battery: Int?,
    val charging: Boolean?,
    val commType: String?,
    val lastStan: String?,
    val lastTxnAt: OffsetDateTime?,
    val apkVersion: String?,
    val firmwareVersion: String?,
    val heartbeatIntervalMin: Int,
)

data class FleetFilter(
    val q: String? = null,
    /** ONLINE, OFFLINE (видян, но не в последните 3 интервала), NEVER (никога) */
    val connectivity: String? = null,
    /** без контакт повече от N дни */
    val staleDays: Int? = null,
    val lowBattery: Boolean = false,
    val organizationId: Long? = null,
)

@Service
class MonitoringService(private val jdbc: JdbcClient) {

    fun summary(u: WebUser): MonitoringSummary {
        val params = mutableMapOf<String, Any>()
        val scope = u.organizationScope?.let { params["scope"] = it; "t.organization_id = :scope" } ?: "TRUE"

        fun int(sql: String): Int = jdbc.sql(sql).params(params).query(Long::class.java).single().toInt()

        val byStatus = jdbc.sql("SELECT t.status, count(*) FROM terminal t WHERE $scope GROUP BY t.status").params(params)
            .query { rs, _ -> rs.getString(1) to rs.getInt(2) }.list().toMap()
        val active = "t.status = 'ACTIVE' AND $scope"
        fun versions(col: String) = jdbc.sql(
            """
            SELECT COALESCE(v.$col, 'unknown') AS ver, count(*) FROM terminal t LEFT JOIN terminal_versions v ON v.terminal_id = t.id
            WHERE $active GROUP BY 1 ORDER BY 2 DESC, 1 LIMIT 8
            """,
        ).params(params).query { rs, _ -> Count(rs.getString(1), rs.getInt(2)) }.list()

        return MonitoringSummary(
            total = byStatus.filterKeys { it != "RETIRED" }.values.sum(),
            byStatus = byStatus,
            online = int("SELECT count(*) FROM terminal t WHERE $active AND $ONLINE"),
            offline = int("SELECT count(*) FROM terminal t WHERE $active AND t.last_seen_at IS NOT NULL AND NOT $ONLINE"),
            neverSeen = int("SELECT count(*) FROM terminal t WHERE $active AND t.last_seen_at IS NULL"),
            noContact24h = int("SELECT count(*) FROM terminal t WHERE $active AND t.last_seen_at < now() - interval '24 hours'"),
            noContact7d = int("SELECT count(*) FROM terminal t WHERE $active AND t.last_seen_at < now() - interval '7 days'"),
            lowBattery = int(
                """
                SELECT count(*) FROM terminal t
                    JOIN LATERAL (SELECT battery, charging FROM heartbeat h WHERE h.terminal_id = t.id ORDER BY received_at DESC LIMIT 1) hb ON TRUE
                WHERE $active AND t.last_seen_at > now() - interval '24 hours' AND hb.battery < $LOW_BATTERY AND hb.charging IS NOT TRUE
                """,
            ),
            apkVersions = versions("apk"),
            firmwareVersions = versions("firmware"),
            updatesSucceeded7d = int("SELECT count(*) FROM terminal_update tu JOIN terminal t ON t.id = tu.terminal_id WHERE $scope AND tu.state = 'SUCC' AND tu.finished_at > now() - interval '7 days'"),
            updatesFailed7d = int("SELECT count(*) FROM terminal_update tu JOIN terminal t ON t.id = tu.terminal_id WHERE $scope AND tu.state = 'FAIL' AND tu.finished_at > now() - interval '7 days'"),
            updatesInProgress = int("SELECT count(*) FROM terminal_update tu JOIN terminal t ON t.id = tu.terminal_id JOIN campaign c ON c.id = tu.campaign_id WHERE $scope AND tu.state IN ('OFFERED', 'DOWNLOADED') AND c.status = 'ACTIVE'"),
            activeCampaigns = jdbc.sql("SELECT count(*) FROM campaign WHERE status = 'ACTIVE'").query(Long::class.java).single().toInt(),
            rklPending = int("SELECT count(*) FROM rkl_request r JOIN terminal t ON t.id = r.terminal_id WHERE $scope AND r.status IN ('PENDING', 'IN_PROGRESS')"),
            rklFailed30d = int("SELECT count(*) FROM rkl_request r JOIN terminal t ON t.id = r.terminal_id WHERE $scope AND r.status IN ('ERROR', 'TIMEOUT', 'NO_PKI', 'INTERRUPTED') AND r.updated_at > now() - interval '30 days'"),
            appLockTemporary = int("SELECT count(*) FROM app_lock a JOIN terminal t ON t.id = a.terminal_id WHERE $scope AND a.must_change"),
            newTerminalsThisWeek = int("SELECT count(*) FROM terminal t WHERE $scope AND t.created_at > now() - interval '7 days'"),
            newTerminalsLastWeek = int("SELECT count(*) FROM terminal t WHERE $scope AND t.created_at BETWEEN now() - interval '14 days' AND now() - interval '7 days'"),
            newMerchantsThisWeek = int("SELECT count(*) FROM merchant t WHERE $scope AND t.created_at > now() - interval '7 days'"),
            newMerchantsLastWeek = int("SELECT count(*) FROM merchant t WHERE $scope AND t.created_at BETWEEN now() - interval '14 days' AND now() - interval '7 days'"),
            generatedAt = OffsetDateTime.now(),
        )
    }

    fun fleet(u: WebUser, f: FleetFilter, page: Int, size: Int, sort: String?): Page<FleetRow> {
        val where = mutableListOf("t.status IN ('ACTIVE', 'BLOCKED')")
        val params = mutableMapOf<String, Any>()
        u.organizationScope?.let { where += "t.organization_id = :scope"; params["scope"] = it }
        f.organizationId?.let { where += "t.organization_id = :org"; params["org"] = it }
        f.q?.trim()?.ifBlank { null }?.let { where += "(t.sn ILIKE :q OR t.tid ILIKE :q OR m.mid ILIKE :q OR m.name ILIKE :q)"; params["q"] = like(it) }
        when (f.connectivity?.uppercase()) {
            "ONLINE" -> where += ONLINE
            "OFFLINE" -> where += "t.last_seen_at IS NOT NULL AND NOT $ONLINE"
            "NEVER" -> where += "t.last_seen_at IS NULL"
        }
        f.staleDays?.let { where += "(t.last_seen_at IS NULL OR t.last_seen_at < now() - make_interval(days => :stale))"; params["stale"] = it.coerceIn(1, 3650) }
        if (f.lowBattery) where += "hb.battery < $LOW_BATTERY AND hb.charging IS NOT TRUE"

        val (key, desc) = (sort ?: "lastSeenAt").split(",").let { it[0] to (it.getOrNull(1)?.lowercase() == "desc") }
        val column = SORTS[key] ?: "t.last_seen_at"
        val order = "$column ${if (desc) "DESC" else "ASC"} NULLS FIRST, t.sn"

        val rows = jdbc.sql(
            """
            SELECT t.id, t.sn, t.tid, o.name AS org, m.name AS merchant, t.status, $ONLINE AS online, t.last_seen_at,
                   t.heartbeat_interval_min, hb.received_at, hb.battery, hb.charging, hb.comm_type, hb.last_stan, hb.last_txn_at,
                   v.apk, v.firmware, count(*) OVER () AS total
            FROM terminal t
                JOIN organization o ON o.id = t.organization_id
                LEFT JOIN location l ON l.id = t.location_id
                LEFT JOIN merchant m ON m.id = l.merchant_id
                LEFT JOIN terminal_versions v ON v.terminal_id = t.id
                LEFT JOIN LATERAL (
                    SELECT received_at, battery, charging, comm_type, last_stan, last_txn_at FROM heartbeat h
                    WHERE h.terminal_id = t.id ORDER BY received_at DESC LIMIT 1
                ) hb ON TRUE
            WHERE ${where.joinToString(" AND ")}
            ORDER BY $order
            LIMIT :limit OFFSET :offset
            """,
        ).params(params).param("limit", size).param("offset", page * size).query { rs, _ -> rs.getLong("total") to rs.toFleet() }.list()
        return Page(rows.map { it.second }, rows.firstOrNull()?.first ?: 0, page, size)
    }

    fun fleetCsv(u: WebUser, f: FleetFilter, sort: String?): ByteArray {
        val rows = fleet(u, f, 0, 50_000, sort).items
        val fmt = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        return Csv.write(
            listOf(
                "serial_number", "tid", "organization", "merchant", "status", "online", "last_seen", "heartbeat", "battery", "charging",
                "connection", "last_stan", "last_transaction", "apk", "firmware",
            ),
            rows.map {
                listOf(
                    it.sn, it.tid, it.organization, it.merchant, it.status, if (it.online) "yes" else "no", it.lastSeenAt?.format(fmt),
                    it.heartbeatAt?.format(fmt), it.battery?.toString(), it.charging?.let { c -> if (c) "yes" else "no" }, it.commType,
                    it.lastStan, it.lastTxnAt?.format(fmt), it.apkVersion, it.firmwareVersion,
                )
            },
        )
    }

    private fun ResultSet.toFleet() = FleetRow(
        getLong("id"), getString("sn"), getString("tid"), getString("org"), getString("merchant"), getString("status"), getBoolean("online"),
        getObject("last_seen_at", OffsetDateTime::class.java), getObject("received_at", OffsetDateTime::class.java),
        getObject("battery") as Int?, getObject("charging") as Boolean?, getString("comm_type"), getString("last_stan"),
        getObject("last_txn_at", OffsetDateTime::class.java), getString("apk"), getString("firmware"), getInt("heartbeat_interval_min"),
    )

    private companion object {
        const val LOW_BATTERY = 20
        const val ONLINE = "COALESCE(t.last_seen_at > now() - make_interval(mins => 3 * t.heartbeat_interval_min), FALSE)"
        val SORTS = mapOf(
            "sn" to "t.sn", "organization" to "o.name", "merchant" to "m.name", "lastSeenAt" to "t.last_seen_at",
            "battery" to "hb.battery", "apkVersion" to "v.apk", "firmwareVersion" to "v.firmware",
        )
    }
}

@RestController
@RequestMapping("/api/monitoring")
class MonitoringController(private val monitoring: MonitoringService, private val current: CurrentUser) {

    @GetMapping("/summary")
    fun summary() = monitoring.summary(current.require(Permission.MONITORING_VIEW))

    @GetMapping("/heartbeats")
    fun heartbeats(
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) connectivity: String?,
        @RequestParam(required = false) staleDays: Int?,
        @RequestParam(required = false) lowBattery: Boolean?,
        @RequestParam(required = false) organizationId: Long?,
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) sort: String?,
    ) = monitoring.fleet(
        current.require(Permission.MONITORING_VIEW), FleetFilter(q, connectivity, staleDays, lowBattery == true, organizationId),
        (page ?: 0).coerceAtLeast(0), pageSize(size), sort,
    )

    @GetMapping("/heartbeats/export")
    fun export(
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) connectivity: String?,
        @RequestParam(required = false) staleDays: Int?,
        @RequestParam(required = false) lowBattery: Boolean?,
        @RequestParam(required = false) organizationId: Long?,
        @RequestParam(required = false) sort: String?,
    ): ResponseEntity<ByteArray> {
        val bytes = monitoring.fleetCsv(
            current.require(Permission.MONITORING_VIEW), FleetFilter(q, connectivity, staleDays, lowBattery == true, organizationId), sort,
        )
        return ResponseEntity.ok().contentType(MediaType("text", "csv", Charsets.UTF_8))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("heartbeat.csv").build().toString())
            .body(bytes)
    }
}
