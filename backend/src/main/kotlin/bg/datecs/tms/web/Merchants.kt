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
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.sql.ResultSet
import java.sql.Types
import java.time.DateTimeException
import java.time.OffsetDateTime
import java.time.ZoneId

data class MerchantRow(
    val id: Long,
    val mid: String,
    val name: String,
    val organization: OrganizationRef,
    val phone: String?,
    val mcc: String?,
    val locations: Int,
    val terminals: Int,
)

data class MerchantForm(
    val organizationId: Long? = null,
    val mid: String? = null,
    val name: String? = null,
    val phone: String? = null,
    val mcc: String? = null,
    val currencyCode: String? = null,
    val countryCode: String? = null,
    val merchantType: String? = null,
    val qsrLimit: BigDecimal? = null,
    val notes: String? = null,
    /**
     * Адрес и бон. При създаване отиват в първата локация (създава се заедно с мърчанта); при редакция – в
     * единствената му локация. Мърчант с 2+ локации се редактира по локации.
     */
    val address: LocationForm? = null,
)

/** Името на първата локация, когато не е зададено. При един обект порталът не показва локацията. */
const val DEFAULT_LOCATION = "Main"

data class LocationForm(
    val name: String? = null,
    val address: String? = null,
    val city: String? = null,
    val state: String? = null,
    val postalCode: String? = null,
    val timezone: String? = null,
    val receiptLine1: String? = null,
    val receiptLine2: String? = null,
)

data class LinkedTerminal(
    val id: Long,
    val sn: String,
    val tid: String?,
    val model: String?,
    val processor: String?,
    val status: String,
    val online: Boolean,
    val lastSeenAt: OffsetDateTime?,
)

data class LocationView(
    val id: Long,
    val name: String,
    val address: String?,
    val city: String?,
    val state: String?,
    val postalCode: String?,
    val timezone: String?,
    val receiptLine1: String?,
    val receiptLine2: String?,
    val terminals: List<LinkedTerminal>,
)

data class MerchantView(
    val id: Long,
    val mid: String,
    val name: String,
    val organization: OrganizationRef,
    val phone: String?,
    val mcc: String?,
    val currencyCode: String?,
    val countryCode: String?,
    val merchantType: String?,
    val qsrLimit: BigDecimal?,
    val notes: String?,
    val createdAt: OffsetDateTime,
    val updatedAt: OffsetDateTime,
    val locations: List<LocationView>,
)

data class LinkRequest(val terminalIds: List<Long> = emptyList())

@Service
class MerchantService(private val jdbc: JdbcClient, private val audit: AuditWriter) {

    fun list(u: WebUser, q: String?, organizationId: Long?, page: Int, size: Int): Page<MerchantRow> {
        val where = mutableListOf("TRUE")
        val params = mutableMapOf<String, Any>()
        u.organizationScope?.let { where += "m.organization_id = :scope"; params["scope"] = it }
        organizationId?.let { where += "m.organization_id = :org"; params["org"] = it }
        q?.trim()?.ifBlank { null }?.let { where += "(m.mid ILIKE :q OR m.name ILIKE :q)"; params["q"] = like(it) }
        val rows = jdbc.sql(
            """
            SELECT m.id, m.mid, m.name, m.organization_id, o.name AS org, o.type AS org_type, m.phone, m.mcc,
                   (SELECT count(*) FROM location l WHERE l.merchant_id = m.id) AS locations,
                   (SELECT count(*) FROM terminal t JOIN location l ON l.id = t.location_id WHERE l.merchant_id = m.id) AS terminals,
                   count(*) OVER () AS total
            FROM merchant m JOIN organization o ON o.id = m.organization_id
            WHERE ${where.joinToString(" AND ")}
            ORDER BY lower(m.name), m.id
            LIMIT :limit OFFSET :offset
            """,
        ).params(params).param("limit", size).param("offset", page * size).query { rs, _ ->
            rs.getLong("total") to MerchantRow(
                rs.getLong("id"), rs.getString("mid"), rs.getString("name"),
                OrganizationRef(rs.getLong("organization_id"), rs.getString("org"), rs.getString("org_type")),
                rs.getString("phone"), rs.getString("mcc"), rs.getInt("locations"), rs.getInt("terminals"),
            )
        }.list()
        return Page(rows.map { it.second }, rows.firstOrNull()?.first ?: 0, page, size)
    }

    fun get(u: WebUser, id: Long): MerchantView {
        val m = jdbc.sql(
            """
            SELECT m.*, o.name AS org, o.type AS org_type FROM merchant m JOIN organization o ON o.id = m.organization_id
            WHERE m.id = :id
            """,
        ).param("id", id).query { rs, _ -> rs.toMerchant() }.optional().orElseThrow { notFound("Merchant not found") }
        if (!u.canSee(m.organization.id)) throw notFound("Merchant not found")

        val terminals = jdbc.sql(
            """
            SELECT t.id, t.sn, t.tid, t.model, COALESCE(t.processor, p.processor) AS processor, t.status, t.last_seen_at,
                   COALESCE(t.last_seen_at > now() - make_interval(mins => 3 * t.heartbeat_interval_min), FALSE) AS online,
                   t.location_id
            FROM terminal t JOIN location l ON l.id = t.location_id
                LEFT JOIN processor_profile p ON p.id = t.processor_profile_id
            WHERE l.merchant_id = :m ORDER BY t.sn
            """,
        ).param("m", id).query { rs, _ ->
            rs.getLong("location_id") to LinkedTerminal(
                rs.getLong("id"), rs.getString("sn"), rs.getString("tid"), rs.getString("model"), rs.getString("processor"),
                rs.getString("status"), rs.getBoolean("online"), rs.getObject("last_seen_at", OffsetDateTime::class.java),
            )
        }.list().groupBy({ it.first }, { it.second })

        val locations = jdbc.sql("SELECT * FROM location WHERE merchant_id = :m ORDER BY lower(name), id").param("m", id)
            .query { rs, _ ->
                val lid = rs.getLong("id")
                LocationView(
                    lid, rs.getString("name"), rs.getString("address"), rs.getString("city"), rs.getString("state"),
                    rs.getString("postal_code"), rs.getString("timezone"), rs.getString("receipt_line1"), rs.getString("receipt_line2"),
                    terminals[lid].orEmpty(),
                )
            }.list()
        return m.copy(locations = locations)
    }

    // Публичните методи с @Transactional са за Web; *Core методите вършат работата в транзакцията на извикващия
    // (CSV импортът ги вика ред по ред в своята транзакция).

    @Transactional
    fun create(u: WebUser, f: MerchantForm, ip: String?): MerchantView = get(u, createCore(u, f, ip))

    @Transactional
    fun update(u: WebUser, id: Long, f: MerchantForm, ip: String?): MerchantView {
        updateCore(u, id, f, ip)
        return get(u, id)
    }

    @Transactional
    fun addLocation(u: WebUser, merchantId: Long, f: LocationForm, ip: String?): MerchantView {
        addLocationCore(u, merchantId, f, ip)
        return get(u, merchantId)
    }

    @Transactional
    fun updateLocation(u: WebUser, locationId: Long, f: LocationForm, ip: String?): MerchantView = get(u, updateLocationCore(u, locationId, f, ip))

    @Transactional
    fun link(u: WebUser, locationId: Long, terminalIds: List<Long>, ip: String?): MerchantView = get(u, linkCore(u, locationId, terminalIds, ip))

    fun createCore(u: WebUser, f: MerchantForm, ip: String?): Long {
        val orgId = f.organizationId ?: u.organizationId
        if (!u.canSee(orgId)) throw forbidden("You can only create merchants in your organization")
        requireOrg(orgId)
        val v = validate(f, null)
        uniqueMid(orgId, v.mid, null)
        val id = jdbc.sql(
            """
            INSERT INTO merchant (organization_id, mid, name, phone, mcc, currency_code, country_code, merchant_type, qsr_limit, notes)
            VALUES (:o, :mid, :name, :phone, :mcc, :cur, :cty, :type, :qsr, :notes) RETURNING id
            """,
        ).param("o", orgId).bindMerchant(v).query(Long::class.java).single()
        audit.write(u.id, orgId, "MERCHANT_CREATE", "MERCHANT", id.toString(), newValue = snapshot(get(u, id)), ip = ip)
        // Първата локация – заедно с мърчанта, с адреса и бона от формуляра.
        addLocationCore(u, id, (f.address ?: LocationForm()).let { it.copy(name = it.name?.trim()?.ifEmpty { null } ?: DEFAULT_LOCATION) }, ip)
        return id
    }

    fun updateCore(u: WebUser, id: Long, f: MerchantForm, ip: String?) {
        val before = get(u, id)
        if (f.organizationId != null && f.organizationId != before.organization.id) throw badRequest("A merchant cannot move to another organization")
        val v = validate(f, before)
        uniqueMid(before.organization.id, v.mid, id)
        jdbc.sql(
            """
            UPDATE merchant SET mid = :mid, name = :name, phone = :phone, mcc = :mcc, currency_code = :cur, country_code = :cty,
                   merchant_type = :type, qsr_limit = :qsr, notes = :notes, updated_at = now()
            WHERE id = :id
            """,
        ).param("id", id).bindMerchant(v).update()
        val after = get(u, id)
        audit.write(u.id, before.organization.id, "MERCHANT_UPDATE", "MERCHANT", id.toString(), snapshot(before), snapshot(after), ip = ip)
        f.address?.let { updateSingleLocation(u, after, it, ip) }
    }

    /** Адресът на мърчант с един обект е адресът на единствената му локация. */
    fun updateSingleLocation(u: WebUser, m: MerchantView, address: LocationForm, ip: String?) {
        when (m.locations.size) {
            0 -> addLocationCore(u, m.id, address.copy(name = address.name ?: DEFAULT_LOCATION), ip)
            1 -> updateLocationCore(u, m.locations[0].id, address.copy(name = null), ip)
            else -> throw badRequest("The merchant has ${m.locations.size} locations – change the address of each location")
        }
    }

    fun addLocationCore(u: WebUser, merchantId: Long, f: LocationForm, ip: String?): Long {
        val m = get(u, merchantId)
        val v = validate(f, null)
        uniqueLocation(merchantId, v.name!!, null)
        val id = jdbc.sql(
            """
            INSERT INTO location (merchant_id, name, address, city, state, postal_code, timezone, receipt_line1, receipt_line2)
            VALUES (:m, :name, :addr, :city, :state, :zip, :tz, :r1, :r2) RETURNING id
            """,
        ).param("m", merchantId).bindLocation(v).query(Long::class.java).single()
        audit.write(u.id, m.organization.id, "LOCATION_CREATE", "LOCATION", id.toString(), newValue = locationSnapshot(v, merchantId), ip = ip)
        return id
    }

    /** Връща id на мърчанта. */
    fun updateLocationCore(u: WebUser, locationId: Long, f: LocationForm, ip: String?): Long {
        val (merchantId, m, before) = location(u, locationId)
        val v = validate(f, before)
        if (v == before.toForm()) return merchantId // без промяна – без запис в одита
        uniqueLocation(merchantId, v.name!!, locationId)
        jdbc.sql(
            """
            UPDATE location SET name = :name, address = :addr, city = :city, state = :state, postal_code = :zip, timezone = :tz,
                   receipt_line1 = :r1, receipt_line2 = :r2, updated_at = now()
            WHERE id = :id
            """,
        ).param("id", locationId).bindLocation(v).update()
        audit.write(
            u.id, m.organization.id, "LOCATION_UPDATE", "LOCATION", locationId.toString(),
            locationSnapshot(before.toForm(), merchantId), locationSnapshot(v, merchantId), ip = ip,
        )
        return merchantId
    }

    /** Терминали от същата организация без локация – кандидати за свързване. */
    fun linkable(u: WebUser, merchantId: Long, q: String?): List<LinkedTerminal> {
        val m = get(u, merchantId)
        val params = mutableMapOf<String, Any>("org" to m.organization.id)
        val search = q?.trim()?.ifBlank { null }?.let { params["q"] = like(it); "AND (t.sn ILIKE :q OR t.tid ILIKE :q)" } ?: ""
        return jdbc.sql(
            """
            SELECT t.id, t.sn, t.tid, t.model, COALESCE(t.processor, p.processor) AS processor, t.status, t.last_seen_at,
                   COALESCE(t.last_seen_at > now() - make_interval(mins => 3 * t.heartbeat_interval_min), FALSE) AS online
            FROM terminal t LEFT JOIN processor_profile p ON p.id = t.processor_profile_id
            WHERE t.organization_id = :org AND t.location_id IS NULL AND t.status IN ('IN_STOCK', 'ACTIVE', 'BLOCKED') $search
            ORDER BY t.sn LIMIT 200
            """,
        ).params(params).query { rs, _ ->
            LinkedTerminal(
                rs.getLong("id"), rs.getString("sn"), rs.getString("tid"), rs.getString("model"), rs.getString("processor"),
                rs.getString("status"), rs.getBoolean("online"), rs.getObject("last_seen_at", OffsetDateTime::class.java),
            )
        }.list()
    }

    /** Връща id на мърчанта. */
    fun linkCore(u: WebUser, locationId: Long, terminalIds: List<Long>, ip: String?): Long {
        val (merchantId, m, _) = location(u, locationId)
        if (terminalIds.isEmpty()) throw badRequest("Select at least one terminal")
        for (tid in terminalIds.distinct()) {
            val t = jdbc.sql("SELECT sn, organization_id, location_id, status, tid FROM terminal WHERE id = :id FOR UPDATE").param("id", tid)
                .query { rs, _ -> listOf(rs.getString(1), rs.getLong(2), rs.getObject(3), rs.getString(4), rs.getString(5)) }
                .optional().orElseThrow { badRequest("Unknown terminal $tid") }
            val (sn, org, loc, status, terminalTid) = t
            if (org != m.organization.id) throw badRequest("Terminal $sn belongs to another organization")
            if (loc != null) throw badRequest("Terminal $sn is already linked to a location")
            if (status !in setOf("IN_STOCK", "ACTIVE", "BLOCKED")) throw badRequest("Terminal $sn is $status – only a terminal in stock can go to a merchant")
            if (terminalTid != null) {
                val clash = jdbc.sql(
                    """
                    SELECT t.sn FROM terminal t JOIN location l ON l.id = t.location_id
                    WHERE l.merchant_id = :m AND t.tid = :tid LIMIT 1
                    """,
                ).param("m", merchantId).param("tid", terminalTid).query(String::class.java).optional().orElse(null)
                if (clash != null) throw badRequest("TID $terminalTid of $sn is already used by $clash of this merchant")
            }
            // От склада при мърчант = активен.
            jdbc.sql(
                "UPDATE terminal SET location_id = :l, status = CASE WHEN status = 'IN_STOCK' THEN 'ACTIVE' ELSE status END, updated_at = now() WHERE id = :id",
            ).param("l", locationId).param("id", tid).update()
            audit.write(
                u.id, m.organization.id, "TERMINAL_LINK", "TERMINAL", tid.toString(),
                newValue = mapOf("sn" to sn, "merchantId" to merchantId, "mid" to m.mid, "locationId" to locationId, "status" to "ACTIVE"), ip = ip,
            )
        }
        return merchantId
    }

    /** Терминал без мърчант получава NYAS в checkVer – спира да получава конфигурация. */
    @Transactional
    fun unlink(u: WebUser, locationId: Long, terminalId: Long, ip: String?): MerchantView {
        val (merchantId, m, _) = location(u, locationId)
        val sn = jdbc.sql("SELECT sn FROM terminal WHERE id = :id AND location_id = :l").param("id", terminalId).param("l", locationId)
            .query(String::class.java).optional().orElseThrow { notFound("Terminal is not linked to this location") }
        jdbc.sql("UPDATE terminal SET location_id = NULL, updated_at = now() WHERE id = :id").param("id", terminalId).update()
        audit.write(
            u.id, m.organization.id, "TERMINAL_UNLINK", "TERMINAL", terminalId.toString(),
            oldValue = mapOf("sn" to sn, "merchantId" to merchantId, "mid" to m.mid, "locationId" to locationId), ip = ip,
        )
        return get(u, merchantId)
    }

    // ---------- проверки ----------

    private data class LocationRef(val merchantId: Long, val merchant: MerchantView, val location: LocationView)

    private fun location(u: WebUser, locationId: Long): LocationRef {
        val merchantId = jdbc.sql("SELECT merchant_id FROM location WHERE id = :id").param("id", locationId)
            .query(Long::class.java).optional().orElseThrow { notFound("Location not found") }
        val m = get(u, merchantId)
        return LocationRef(merchantId, m, m.locations.first { it.id == locationId })
    }

    private fun validate(f: MerchantForm, before: MerchantView?): MerchantForm {
        val mid = (f.mid ?: before?.mid)?.trim().orEmpty()
        val name = (f.name ?: before?.name)?.trim().orEmpty()
        if (!MID.matches(mid)) throw badRequest("MID: 1–32 letters or digits")
        if (name.isEmpty() || name.length > 100) throw badRequest("Name is required (up to 100 characters)")
        val mcc = text(f.mcc, before?.mcc, 4)
        if (mcc != null && !Regex("^\\d{4}$").matches(mcc)) throw badRequest("MCC must be 4 digits")
        val cur = text(f.currencyCode, before?.currencyCode, 3)
        if (cur != null && !Regex("^\\d{3}$").matches(cur)) throw badRequest("Currency code must be 3 digits (ISO 4217, e.g. 840)")
        val cty = text(f.countryCode, before?.countryCode, 3)
        if (cty != null && !Regex("^\\d{3}$").matches(cty)) throw badRequest("Country code must be 3 digits (ISO 3166, e.g. 840)")
        val qsr = f.qsrLimit ?: before?.qsrLimit
        if (qsr != null && (qsr.signum() < 0 || qsr.scale() > 2 || qsr > BigDecimal("9999999999.99"))) throw badRequest("QSR limit must be a positive amount")
        return MerchantForm(
            mid = mid, name = name, phone = text(f.phone, before?.phone, 32), mcc = mcc, currencyCode = cur, countryCode = cty,
            merchantType = text(f.merchantType, before?.merchantType, 32), qsrLimit = qsr, notes = text(f.notes, before?.notes, 2000),
        )
    }

    private fun validate(f: LocationForm, before: LocationView?): LocationForm {
        val name = (f.name ?: before?.name)?.trim().orEmpty()
        if (name.isEmpty() || name.length > 100) throw badRequest("Location name is required (up to 100 characters)")
        val tz = text(f.timezone, before?.timezone, 64)
        if (tz != null) try { ZoneId.of(tz) } catch (_: DateTimeException) { throw badRequest("Unknown time zone $tz (use e.g. America/Denver)") }
        return LocationForm(
            name = name,
            address = text(f.address, before?.address, 200),
            city = text(f.city, before?.city, 100),
            state = text(f.state, before?.state, 64),
            postalCode = text(f.postalCode, before?.postalCode, 16),
            timezone = tz,
            receiptLine1 = text(f.receiptLine1, before?.receiptLine1, 64),
            receiptLine2 = text(f.receiptLine2, before?.receiptLine2, 64),
        )
    }

    /** null в заявката = без промяна; празен низ = изтриване. */
    private fun text(new: String?, old: String?, max: Int): String? {
        val v = if (new != null) new.trim().ifEmpty { null } else old
        if (v != null && v.length > max) throw badRequest("Value '${v.take(20)}…' is longer than $max characters")
        return v
    }

    private fun uniqueMid(orgId: Long, mid: String?, exceptId: Long?) {
        val exists = jdbc.sql("SELECT 1 FROM merchant WHERE organization_id = :o AND mid = :mid AND id <> :id")
            .param("o", orgId).param("mid", mid).param("id", exceptId ?: -1).query(Int::class.java).optional().isPresent
        if (exists) throw badRequest("A merchant with MID $mid already exists in this organization")
    }

    private fun uniqueLocation(merchantId: Long, name: String, exceptId: Long?) {
        val exists = jdbc.sql("SELECT 1 FROM location WHERE merchant_id = :m AND name = :n AND id <> :id")
            .param("m", merchantId).param("n", name).param("id", exceptId ?: -1).query(Int::class.java).optional().isPresent
        if (exists) throw badRequest("Location $name already exists for this merchant")
    }

    private fun requireOrg(id: Long) {
        jdbc.sql("SELECT 1 FROM organization WHERE id = :id").param("id", id).query(Int::class.java).optional()
            .orElseThrow { badRequest("Unknown organization") }
    }

    private fun JdbcClient.StatementSpec.bindMerchant(v: MerchantForm) = this
        .param("mid", v.mid).param("name", v.name)
        .param("phone", v.phone, Types.VARCHAR).param("mcc", v.mcc, Types.VARCHAR)
        .param("cur", v.currencyCode, Types.VARCHAR).param("cty", v.countryCode, Types.VARCHAR)
        .param("type", v.merchantType, Types.VARCHAR).param("qsr", v.qsrLimit, Types.NUMERIC)
        .param("notes", v.notes, Types.VARCHAR)

    private fun JdbcClient.StatementSpec.bindLocation(v: LocationForm) = this
        .param("name", v.name).param("addr", v.address, Types.VARCHAR).param("city", v.city, Types.VARCHAR)
        .param("state", v.state, Types.VARCHAR).param("zip", v.postalCode, Types.VARCHAR).param("tz", v.timezone, Types.VARCHAR)
        .param("r1", v.receiptLine1, Types.VARCHAR).param("r2", v.receiptLine2, Types.VARCHAR)

    private fun ResultSet.toMerchant() = MerchantView(
        getLong("id"), getString("mid"), getString("name"),
        OrganizationRef(getLong("organization_id"), getString("org"), getString("org_type")),
        getString("phone"), getString("mcc"), getString("currency_code"), getString("country_code"), getString("merchant_type"),
        getBigDecimal("qsr_limit"), getString("notes"),
        getObject("created_at", OffsetDateTime::class.java), getObject("updated_at", OffsetDateTime::class.java), emptyList(),
    )

    private fun LocationView.toForm() = LocationForm(name, address, city, state, postalCode, timezone, receiptLine1, receiptLine2)

    private fun snapshot(m: MerchantView) = mapOf(
        "mid" to m.mid, "name" to m.name, "phone" to m.phone, "mcc" to m.mcc, "currencyCode" to m.currencyCode,
        "countryCode" to m.countryCode, "merchantType" to m.merchantType, "qsrLimit" to m.qsrLimit, "notes" to m.notes,
    )

    private fun locationSnapshot(l: LocationForm, merchantId: Long) = mapOf(
        "merchantId" to merchantId, "name" to l.name, "address" to l.address, "city" to l.city, "state" to l.state,
        "postalCode" to l.postalCode, "timezone" to l.timezone, "receiptLine1" to l.receiptLine1, "receiptLine2" to l.receiptLine2,
    )

    private companion object {
        val MID = Regex("^[A-Za-z0-9]{1,32}$")
    }
}

fun like(s: String) = "%" + s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

@RestController
@RequestMapping("/api")
class MerchantController(private val merchants: MerchantService, private val current: CurrentUser) {

    @GetMapping("/merchants")
    fun list(
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) organizationId: Long?,
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) size: Int?,
    ) = merchants.list(current.require(Permission.MERCHANTS_VIEW), q, organizationId, (page ?: 0).coerceAtLeast(0), pageSize(size))

    @GetMapping("/merchants/{id}")
    fun get(@PathVariable id: Long) = merchants.get(current.require(Permission.MERCHANTS_VIEW), id)

    @PostMapping("/merchants")
    fun create(@RequestBody f: MerchantForm, http: HttpServletRequest) =
        merchants.create(current.require(Permission.MERCHANTS_MANAGE), f, http.remoteAddr)

    @PatchMapping("/merchants/{id}")
    fun update(@PathVariable id: Long, @RequestBody f: MerchantForm, http: HttpServletRequest) =
        merchants.update(current.require(Permission.MERCHANTS_MANAGE), id, f, http.remoteAddr)

    @PostMapping("/merchants/{id}/locations")
    fun addLocation(@PathVariable id: Long, @RequestBody f: LocationForm, http: HttpServletRequest) =
        merchants.addLocation(current.require(Permission.MERCHANTS_MANAGE), id, f, http.remoteAddr)

    @PatchMapping("/locations/{id}")
    fun updateLocation(@PathVariable id: Long, @RequestBody f: LocationForm, http: HttpServletRequest) =
        merchants.updateLocation(current.require(Permission.MERCHANTS_MANAGE), id, f, http.remoteAddr)

    @GetMapping("/merchants/{id}/linkable-terminals")
    fun linkable(@PathVariable id: Long, @RequestParam(required = false) q: String?) =
        merchants.linkable(current.require(Permission.MERCHANTS_MANAGE), id, q)

    @PostMapping("/locations/{id}/terminals")
    fun link(@PathVariable id: Long, @RequestBody req: LinkRequest, http: HttpServletRequest) =
        merchants.link(current.require(Permission.MERCHANTS_MANAGE), id, req.terminalIds, http.remoteAddr)

    @DeleteMapping("/locations/{id}/terminals/{terminalId}")
    fun unlink(@PathVariable id: Long, @PathVariable terminalId: Long, http: HttpServletRequest) =
        merchants.unlink(current.require(Permission.MERCHANTS_MANAGE), id, terminalId, http.remoteAddr)
}
