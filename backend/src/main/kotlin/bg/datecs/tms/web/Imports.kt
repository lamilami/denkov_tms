package bg.datecs.tms.web

import bg.datecs.tms.audit.AuditContext
import bg.datecs.tms.audit.AuditWriter
import bg.datecs.tms.common.Csv
import bg.datecs.tms.common.Json
import bg.datecs.tms.crypto.SecretCipher
import bg.datecs.tms.pos.SecretKind
import com.fasterxml.jackson.databind.JsonNode
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import java.time.OffsetDateTime
import java.util.Base64

// ---------- видове импорт и колони ----------

data class ImportColumn(val name: String, val required: Boolean, val description: String, val aliases: List<String> = emptyList())

enum class ImportType(val label: String, val description: String, val columns: List<ImportColumn>, val dynamicColumns: String? = null) {
    MERCHANTS(
        "Merchants",
        "One row per merchant (MID). A new MID creates the merchant with its address; an existing MID updates it " +
            "(empty cells keep the current value). Only for a merchant with several locations: one row per location with the location column.",
        listOf(
            ImportColumn("mid", true, "Merchant ID from the processor", listOf("merchant_id")),
            ImportColumn("name", false, "Merchant name on the receipt – required for a new merchant", listOf("merchant_name")),
            ImportColumn("phone", false, "Phone"),
            ImportColumn("mcc", false, "Merchant category code, 4 digits"),
            ImportColumn("currency_code", false, "ISO 4217 numeric, e.g. 840", listOf("currency")),
            ImportColumn("country_code", false, "ISO 3166 numeric, e.g. 840", listOf("country")),
            ImportColumn("merchant_type", false, "Merchant type"),
            ImportColumn("qsr_limit", false, "No-signature limit, e.g. 25.00", listOf("qsr")),
            ImportColumn("notes", false, "Notes about the merchant"),
            ImportColumn("location", false, "Only for a merchant with several locations: the location name", listOf("location_name")),
            ImportColumn("address", false, "Street address"),
            ImportColumn("city", false, "City"),
            ImportColumn("state", false, "State or province"),
            ImportColumn("postal_code", false, "Postal code", listOf("zip", "zip_code", "postcode")),
            ImportColumn("timezone", false, "IANA time zone, e.g. America/Denver", listOf("time_zone")),
            ImportColumn("receipt_line1", false, "Receipt line 1", listOf("receipt_line_1")),
            ImportColumn("receipt_line2", false, "Receipt line 2", listOf("receipt_line_2")),
        ),
    ),
    TERMINALS_STOCK(
        "Terminals into stock",
        "One row per device. Each serial number is added to stock (it must not exist yet).",
        listOf(
            ImportColumn("serial_number", true, "Serial number of the device", listOf("sn", "serial", "serial_no")),
            ImportColumn("model", false, "Model from Administration → Models, e.g. DX8000"),
            ImportColumn("environment", false, "PRODUCTION (default) or DEVELOPMENT", listOf("env")),
            ImportColumn("purchase_order", false, "Purchase order number", listOf("po", "po_number")),
            ImportColumn("notes", false, "Notes"),
        ),
    ),
    TERMINALS_ASSIGN(
        "Assign terminals to merchants",
        "One row per terminal: sets the TID and processor settings and links the terminal (from stock) to the merchant's location.",
        listOf(
            ImportColumn("serial_number", true, "Serial number of a terminal in stock", listOf("sn", "serial", "serial_no")),
            ImportColumn("mid", true, "MID of the merchant", listOf("merchant_id")),
            ImportColumn("location", false, "Location name – may be empty when the merchant has exactly one location", listOf("location_name")),
            ImportColumn("tid", true, "Terminal ID from the processor, unique within the merchant", listOf("terminal_id")),
            ImportColumn("processor", false, "TSYS or FISERV – may come from the profile"),
            ImportColumn("fiserv_project", false, "RDA059, RDA068, RDA074 or RDA075 – may come from the profile", listOf("project")),
            ImportColumn("profile", false, "Name of the processor profile", listOf("processor_profile")),
            ImportColumn("heartbeat_interval", false, "Minutes, 1–1440", listOf("heartbeat_interval_min")),
        ),
        "field:<name> – own processor field of the terminal (e.g. field:terminalNumber); " +
            "secret:<kind> – processor secret: secret:TSYS_AUTH_CODE, secret:TSYS_FACTOR1, secret:TSYS_FACTOR2, secret:TSYS_GENKEY, secret:FISERV_DID",
    ),
}

data class ImportRowView(val line: Int, val status: String, val item: String?, val action: String?, val message: String?)

data class ImportJobView(
    val id: Long,
    val type: ImportType,
    val organization: OrganizationRef,
    val fileName: String,
    val status: String,
    val total: Int,
    val valid: Int,
    val errors: Int,
    val applied: Int,
    val failed: Int,
    val createdAt: OffsetDateTime,
    val createdBy: String,
    val finishedAt: OffsetDateTime?,
    val finishedBy: String?,
    val hasSecrets: Boolean,
    val rows: List<ImportRowView>?,
)

data class ApplyImportRequest(val skipErrors: Boolean = false)

/**
 * CSV импорт в две стъпки:
 *  1. **Проверка** – всеки ред се изпълнява със същия код като ръчната работа в портала, в транзакция, която накрая се
 *     връща назад (нищо не се записва). Резултатът се пази: за всеки ред какво ще стане или каква е грешката.
 *  2. **Прилагане** – редовете се изпълняват наново, всеки в своя транзакция; редовете с грешки се пропускат само ако
 *     потребителят го е избрал.
 * Тайните от файла се пазят криптирани до прилагането и се изтриват след него (или след отказ / 24 ч.).
 */
@Service
class ImportService(
    private val jdbc: JdbcClient,
    private val merchants: MerchantService,
    private val terminals: TerminalAdminService,
    private val cipher: SecretCipher,
    private val audit: AuditWriter,
    txManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tx = TransactionTemplate(txManager)

    private class Header(
        val original: List<String>,
        /** каноничното име на колона → индекс */
        val columns: Map<String, Int>,
        val fields: Map<String, Int>,
        val secrets: Map<String, Int>,
    )

    private class ParsedRow(
        val line: Int,
        val cells: Map<String, String>,
        val fields: Map<String, String>,
        val secrets: Map<String, String>,
    ) {
        fun v(name: String): String? = cells[name]?.trim()?.ifEmpty { null }
    }

    private data class RowResult(val line: Int, val status: String, val item: String?, val action: String?, val message: String?)

    // ---------- 1. проверка ----------

    fun validate(u: WebUser, type: ImportType, organizationId: Long?, fileName: String, bytes: ByteArray, ip: String?): ImportJobView {
        val orgId = organizationId ?: u.organizationId
        if (!u.canSee(orgId)) throw forbidden("You can only import into your organization")
        jdbc.sql("SELECT 1 FROM organization WHERE id = :id").param("id", orgId).query(Int::class.java).optional()
            .orElseThrow { badRequest("Unknown organization") }
        if (bytes.isEmpty()) throw badRequest("The file is empty")
        if (bytes.size > MAX_BYTES) throw badRequest("The file is larger than ${MAX_BYTES / 1_000_000} MB")

        val table = try {
            Csv.parse(Csv.decode(bytes), maxRecords = MAX_ROWS)
        } catch (e: Csv.CsvException) {
            throw badRequest(e.message ?: "Invalid CSV")
        }
        val header = header(type, table.header)
        checkPermissions(u, type, header.secrets.isNotEmpty())
        if (table.records.isEmpty()) throw badRequest("The file has a header but no rows")
        if (table.records.size > MAX_ROWS) throw badRequest("The file has more than $MAX_ROWS rows")

        val rows = table.records.map { rec ->
            fun cell(i: Int) = rec.cells.getOrElse(i) { "" }
            ParsedRow(
                rec.line,
                header.columns.mapValues { cell(it.value) },
                header.fields.mapValues { cell(it.value) }.filterValues { it.isNotBlank() },
                header.secrets.mapValues { cell(it.value) }.filterValues { it.isNotBlank() },
            )
        }

        val results = checkRows(u, type, orgId, rows, ip)
        val errors = results.count { it.status == "ERROR" }

        // Файлът за проследимост – без стойностите на тайните.
        val secretIdx = header.secrets.values.toSet()
        val redacted = String(
            Csv.write(table.header, table.records.map { r -> r.cells.mapIndexed { i, c -> if (i in secretIdx && c.isNotBlank()) "***" else c } }),
            Charsets.UTF_8,
        ).removePrefix("﻿")

        return tx.execute {
            val jobId = jdbc.sql(
                """
                INSERT INTO import_job (organization_id, created_by, type, file_name, columns, file_redacted, status, total, valid, errors)
                VALUES (:o, :u, :t, :f, CAST(:c AS jsonb), :r, 'VALIDATED', :total, :valid, :errors) RETURNING id
                """,
            ).param("o", orgId).param("u", u.id).param("t", type.name).param("f", fileName.take(200))
                .param("c", Json.write(table.header)).param("r", redacted)
                .param("total", rows.size).param("valid", rows.size - errors).param("errors", errors)
                .query(Long::class.java).single()
            val byLine = results.associateBy { it.line }
            for (r in rows) {
                val res = byLine.getValue(r.line)
                val data = mapOf(
                    "cells" to r.cells,
                    "fields" to r.fields,
                    "secrets" to r.secrets.mapValues { Base64.getEncoder().encodeToString(cipher.encrypt(it.value)) },
                )
                jdbc.sql(
                    "INSERT INTO import_row (job_id, line_no, data, status, item, action, message) VALUES (:j, :l, CAST(:d AS jsonb), :s, :i, :a, :m)",
                ).param("j", jobId).param("l", r.line).param("d", Json.write(data)).param("s", res.status)
                    .param("i", res.item, java.sql.Types.VARCHAR).param("a", res.action, java.sql.Types.VARCHAR)
                    .param("m", res.message, java.sql.Types.VARCHAR).update()
            }
            audit.write(
                u.id, orgId, "IMPORT_CHECK", "IMPORT", jobId.toString(),
                newValue = mapOf("type" to type.name, "file" to fileName, "rows" to rows.size, "errors" to errors), ip = ip,
            )
            jobId
        }!!.let { get(u, it) }
    }

    /** Изпълнява всеки ред в транзакция, която накрая се връща назад – същите проверки като при запис. */
    private fun checkRows(u: WebUser, type: ImportType, orgId: Long, rows: List<ParsedRow>, ip: String?): List<RowResult> {
        val results = mutableListOf<RowResult>()
        val seen = mutableMapOf<String, Int>()
        tx.executeWithoutResult { status ->
            for (r in rows) {
                val item = item(type, r)
                val dupKey = duplicateKey(type, r)
                val first = dupKey?.let { seen.putIfAbsent(it, r.line) }
                if (first != null) {
                    results += RowResult(r.line, "ERROR", item, null, "Same ${if (type == ImportType.MERCHANTS) "MID and location" else "serial number"} as line $first")
                    continue
                }
                val sp = status.createSavepoint()
                try {
                    val action = AuditContext.withReason("CSV import check") { process(u, type, orgId, r, ip) }
                    status.releaseSavepoint(sp)
                    results += RowResult(r.line, "OK", item, action, null)
                } catch (e: Exception) {
                    status.rollbackToSavepoint(sp)
                    results += RowResult(r.line, "ERROR", item, null, message(e))
                }
            }
            status.setRollbackOnly()
        }
        return results
    }

    // ---------- 2. прилагане ----------

    fun apply(u: WebUser, jobId: Long, skipErrors: Boolean, ip: String?): ImportJobView {
        val job = get(u, jobId, withRows = false)
        checkPermissions(u, job.type, job.hasSecrets)
        if (job.status != "VALIDATED") throw ApiException(HttpStatus.CONFLICT, "This import is ${job.status.lowercase()} – upload the file again")
        if (job.errors > 0 && !skipErrors) {
            throw badRequest("${job.errors} row(s) have errors – fix the file and upload it again, or choose to skip those rows")
        }
        val started = jdbc.sql("UPDATE import_job SET status = 'APPLYING' WHERE id = :id AND status = 'VALIDATED'").param("id", jobId).update()
        if (started == 0) throw ApiException(HttpStatus.CONFLICT, "The import is already running or finished")

        val rows = jdbc.sql("SELECT line_no, data::text, status FROM import_row WHERE job_id = :j ORDER BY line_no")
            .param("j", jobId).query { rs, _ -> Triple(rs.getInt(1), rs.getString(2), rs.getString(3)) }.list()
        var applied = 0
        var failed = 0
        try {
            for ((line, data, status) in rows) {
                if (status == "ERROR") {
                    setRow(jobId, line, "SKIPPED", null, null)
                    continue
                }
                val r = parsedFrom(line, Json.mapper.readTree(data))
                try {
                    tx.executeWithoutResult {
                        val action = AuditContext.withReason("CSV import #$jobId (${job.fileName}), line $line") {
                            process(u, job.type, job.organization.id, r, ip)
                        }
                        setRow(jobId, line, "APPLIED", action, null)
                    }
                    applied++
                } catch (e: Exception) {
                    failed++
                    setRow(jobId, line, "FAILED", null, message(e))
                }
            }
        } finally {
            jdbc.sql(
                """
                UPDATE import_job SET status = 'APPLIED', applied = :a, failed = :f, finished_at = now(), finished_by = :u WHERE id = :id
                """,
            ).param("a", applied).param("f", failed).param("u", u.id).param("id", jobId).update()
            stripSecrets(jobId)
            audit.write(
                u.id, job.organization.id, "IMPORT_APPLY", "IMPORT", jobId.toString(),
                newValue = mapOf("type" to job.type.name, "file" to job.fileName, "applied" to applied, "failed" to failed, "skipped" to job.errors),
                ip = ip,
            )
        }
        return get(u, jobId)
    }

    fun cancel(u: WebUser, jobId: Long, ip: String?): ImportJobView {
        val job = get(u, jobId, withRows = false)
        checkPermissions(u, job.type, false)
        val n = jdbc.sql("UPDATE import_job SET status = 'CANCELLED', finished_at = now(), finished_by = :u WHERE id = :id AND status = 'VALIDATED'")
            .param("u", u.id).param("id", jobId).update()
        if (n == 0) throw ApiException(HttpStatus.CONFLICT, "Only an import that was checked but not applied can be cancelled")
        stripSecrets(jobId)
        audit.write(u.id, job.organization.id, "IMPORT_CANCEL", "IMPORT", jobId.toString(), newValue = mapOf("file" to job.fileName), ip = ip)
        return get(u, jobId)
    }

    /** Непотвърден импорт изтича след 24 ч. – тайните от файла се изтриват. */
    @Scheduled(fixedDelay = 3_600_000, initialDelay = 60_000)
    fun expire() {
        val ids = jdbc.sql(
            "UPDATE import_job SET status = 'EXPIRED', finished_at = now() WHERE status = 'VALIDATED' AND created_at < now() - interval '24 hours' RETURNING id",
        ).query(Long::class.java).list()
        ids.forEach(::stripSecrets)
        if (ids.isNotEmpty()) log.info("Expired {} unconfirmed import(s)", ids.size)
    }

    private fun stripSecrets(jobId: Long) {
        jdbc.sql("UPDATE import_row SET data = data - 'secrets' WHERE job_id = :j").param("j", jobId).update()
    }

    private fun setRow(jobId: Long, line: Int, status: String, action: String?, message: String?) {
        jdbc.sql("UPDATE import_row SET status = :s, action = COALESCE(:a, action), message = COALESCE(:m, message) WHERE job_id = :j AND line_no = :l")
            .param("s", status).param("a", action, java.sql.Types.VARCHAR).param("m", message, java.sql.Types.VARCHAR)
            .param("j", jobId).param("l", line).update()
    }

    // ---------- обработка на един ред ----------

    private fun process(u: WebUser, type: ImportType, orgId: Long, r: ParsedRow, ip: String?): String = when (type) {
        ImportType.MERCHANTS -> processMerchant(u, orgId, r, ip)
        ImportType.TERMINALS_STOCK -> processStock(u, orgId, r, ip)
        ImportType.TERMINALS_ASSIGN -> processAssign(u, orgId, r, ip)
    }

    private fun processMerchant(u: WebUser, orgId: Long, r: ParsedRow, ip: String?): String {
        val mid = r.v("mid") ?: throw badRequest("MID is required")
        val qsr = r.v("qsr_limit")?.let { it.replace(',', '.').toBigDecimalOrNull() ?: throw badRequest("QSR limit must be a number") }
        val form = MerchantForm(
            mid = mid, name = r.v("name"), phone = r.v("phone"), mcc = r.v("mcc"), currencyCode = r.v("currency_code"),
            countryCode = r.v("country_code"), merchantType = r.v("merchant_type"), qsrLimit = qsr, notes = r.v("notes"),
        )
        val loc = r.v("location")
        val lf = LocationForm(
            name = loc, address = r.v("address"), city = r.v("city"), state = r.v("state"), postalCode = r.v("postal_code"),
            timezone = r.v("timezone"), receiptLine1 = r.v("receipt_line1"), receiptLine2 = r.v("receipt_line2"),
        )
        val hasAddress = listOf(lf.address, lf.city, lf.state, lf.postalCode, lf.timezone, lf.receiptLine1, lf.receiptLine2).any { it != null }

        val actions = mutableListOf<String>()
        val existing = jdbc.sql("SELECT id FROM merchant WHERE organization_id = :o AND mid = :mid").param("o", orgId).param("mid", mid)
            .query(Long::class.java).optional().orElse(null)
        if (existing == null) {
            // Нов мърчант – заедно с първата си локация (по подразбиране „Main“, скрита при един обект).
            if (form.name == null) throw badRequest("Name is required for a new merchant")
            merchants.createCore(u, form.copy(organizationId = orgId, address = lf), ip)
            return if (loc != null) "Create merchant with location $loc" else "Create merchant"
        }

        val view = merchants.get(u, existing)
        if (merchantChanged(view, form)) {
            merchants.updateCore(u, existing, form, ip)
            actions += "Update merchant"
        }
        if (loc == null) {
            // Без колона location: адресът е на единствената локация.
            if (hasAddress) {
                val current = merchants.get(u, existing)
                val single = current.locations.singleOrNull()
                if (single == null || locationChanged(single, lf)) {
                    merchants.updateSingleLocation(u, current, lf, ip)
                    actions += "Update address"
                }
            }
        } else {
            val locId = locationId(existing, loc)
            if (locId == null) {
                merchants.addLocationCore(u, existing, lf, ip)
                actions += "Add location $loc"
            } else {
                val lv = merchants.get(u, existing).locations.first { it.id == locId }
                if (locationChanged(lv, lf)) {
                    merchants.updateLocationCore(u, locId, lf.copy(name = null), ip)
                    actions += "Update location ${lv.name}"
                }
            }
        }
        return actions.ifEmpty { listOf("No changes") }.joinToString("; ")
    }

    private fun processStock(u: WebUser, orgId: Long, r: ParsedRow, ip: String?): String {
        val sn = r.v("serial_number")?.uppercase() ?: throw badRequest("Serial number is required")
        val env = r.v("environment")?.uppercase()?.let { ENV_ALIASES[it] ?: it }
        terminals.createCore(
            u,
            TerminalForm(sn = sn, organizationId = orgId, model = r.v("model"), environment = env, purchaseOrder = r.v("purchase_order"), notes = r.v("notes")),
            ip,
        )
        return "Add to stock"
    }

    private fun processAssign(u: WebUser, orgId: Long, r: ParsedRow, ip: String?): String {
        val sn = r.v("serial_number") ?: throw badRequest("Serial number is required")
        val t = jdbc.sql("SELECT id, organization_id, location_id FROM terminal WHERE upper(sn) = upper(:sn)").param("sn", sn)
            .query { rs, _ -> Triple(rs.getLong(1), rs.getLong(2), rs.getObject(3) as Long?) }.optional().orElse(null)
        if (t == null || t.second != orgId) throw badRequest("Unknown terminal $sn in this organization")
        val mid = r.v("mid") ?: throw badRequest("MID is required")
        val merchantId = jdbc.sql("SELECT id FROM merchant WHERE organization_id = :o AND mid = :mid").param("o", orgId).param("mid", mid)
            .query(Long::class.java).optional().orElseThrow { badRequest("Unknown merchant MID $mid – import the merchants first") }
        val locName = r.v("location")
        val locations = jdbc.sql("SELECT id, name FROM location WHERE merchant_id = :m ORDER BY id").param("m", merchantId)
            .query { rs, _ -> rs.getLong(1) to rs.getString(2) }.list()
        val (locId, locLabel) = when {
            locName != null -> locations.firstOrNull { it.second.equals(locName, ignoreCase = true) }
                ?: throw badRequest("Merchant $mid has no location '$locName'")
            locations.size == 1 -> locations[0]
            locations.isEmpty() -> throw badRequest("Merchant $mid has no location – add one first")
            else -> throw badRequest("Merchant $mid has ${locations.size} locations – fill in the location column")
        }
        if (t.third != null && t.third != locId) {
            throw badRequest("Terminal $sn is already at another location – return it to stock or unlink it first")
        }
        val tid = r.v("tid") ?: throw badRequest("TID is required")
        val profileId = r.v("profile")?.let { name ->
            jdbc.sql("SELECT id FROM processor_profile WHERE lower(name) = lower(:n) AND (organization_id IS NULL OR organization_id = :o)")
                .param("n", name).param("o", orgId).query(Long::class.java).optional()
                .orElseThrow { badRequest("Unknown processor profile '$name'") }
        }
        val heartbeat = r.v("heartbeat_interval")?.let { it.toIntOrNull() ?: throw badRequest("Heartbeat interval must be a whole number of minutes") }
        val config: Map<String, Any?>? = if (r.fields.isEmpty()) null else {
            val current = jdbc.sql("SELECT processor_config::text FROM terminal WHERE id = :id").param("id", t.first).query(String::class.java).single()
            Json.toMap(current) + r.fields
        }
        terminals.updateCore(
            u, t.first,
            TerminalForm(
                tid = tid, processor = r.v("processor"), fiservProject = r.v("fiserv_project"), processorProfileId = profileId,
                processorConfig = config, heartbeatIntervalMin = heartbeat,
            ),
            ip,
        )
        for ((kind, value) in r.secrets) terminals.setSecretCore(u, t.first, kind, value, ip)
        return if (t.third == null) {
            merchants.linkCore(u, locId, listOf(t.first), ip)
            "Assign to $mid / $locLabel, TID $tid" + if (r.secrets.isNotEmpty()) ", ${r.secrets.size} secret(s)" else ""
        } else {
            "Update settings at $mid / $locLabel, TID $tid" + if (r.secrets.isNotEmpty()) ", ${r.secrets.size} secret(s)" else ""
        }
    }

    // ---------- помощни ----------

    private fun header(type: ImportType, raw: List<String>): Header {
        val byName = type.columns.flatMap { c -> (listOf(c.name) + c.aliases).map { it to c.name } }.toMap()
        val columns = mutableMapOf<String, Int>()
        val fields = mutableMapOf<String, Int>()
        val secrets = mutableMapOf<String, Int>()
        val unknown = mutableListOf<String>()
        raw.forEachIndexed { i, h ->
            val t = h.trim()
            val lower = t.lowercase()
            when {
                t.isEmpty() -> unknown += "(empty header in column ${i + 1})"
                type == ImportType.TERMINALS_ASSIGN && lower.startsWith("field:") -> {
                    val name = t.substring(6).trim()
                    if (!FIELD.matches(name)) throw badRequest("Invalid field column '$t' – use field:<name>, e.g. field:terminalNumber")
                    if (name.lowercase() in SECRET_FIELD_NAMES) throw badRequest("'$t' is a processor secret – use a secret:<kind> column")
                    if (fields.put(name, i) != null) throw badRequest("Column '$t' appears twice")
                }
                type == ImportType.TERMINALS_ASSIGN && lower.startsWith("secret:") -> {
                    val kind = SecretKind.of(t.substring(7).trim().uppercase())
                        ?: throw badRequest("Unknown secret column '$t' – use one of ${SecretKind.entries.joinToString { "secret:" + it.name }}")
                    if (secrets.put(kind.name, i) != null) throw badRequest("Column '$t' appears twice")
                }
                else -> {
                    val canonical = byName[normalize(t)]
                    if (canonical == null) unknown += t
                    else if (columns.put(canonical, i) != null) throw badRequest("Column '$t' appears twice")
                }
            }
        }
        if (unknown.isNotEmpty()) {
            throw badRequest(
                "Unknown column(s): ${unknown.joinToString()}. Expected: ${type.columns.joinToString { it.name }}" +
                    (type.dynamicColumns?.let { "; $it" } ?: ""),
            )
        }
        val missing = type.columns.filter { it.required && it.name !in columns }.map { it.name }
        if (missing.isNotEmpty()) throw badRequest("Missing required column(s): ${missing.joinToString()}")
        return Header(raw, columns, fields, secrets)
    }

    private fun normalize(h: String) = h.trim().lowercase().replace(Regex("[\\s\\-.]+"), "_")

    private fun checkPermissions(u: WebUser, type: ImportType, hasSecrets: Boolean) {
        val needed = when (type) {
            ImportType.MERCHANTS -> listOf(Permission.MERCHANTS_MANAGE)
            ImportType.TERMINALS_STOCK -> listOf(Permission.TERMINALS_MANAGE)
            ImportType.TERMINALS_ASSIGN -> listOf(Permission.TERMINALS_MANAGE, Permission.MERCHANTS_MANAGE)
        } + if (hasSecrets) listOf(Permission.SECRETS_MANAGE) else emptyList()
        val missing = needed.filterNot { u.has(it) }
        if (missing.isNotEmpty()) throw forbidden("Your role cannot import this file (${missing.joinToString { it.name.lowercase() }})")
    }

    private fun item(type: ImportType, r: ParsedRow): String? = when (type) {
        ImportType.MERCHANTS -> listOfNotNull(r.v("mid"), r.v("location")).joinToString(" / ").ifEmpty { null }
        else -> r.v("serial_number")?.uppercase()
    }

    private fun duplicateKey(type: ImportType, r: ParsedRow): String? = when (type) {
        ImportType.MERCHANTS -> r.v("mid")?.let { it + "\u0000" + (r.v("location")?.lowercase() ?: "") }
        else -> r.v("serial_number")?.uppercase()
    }

    private fun locationId(merchantId: Long, name: String): Long? =
        jdbc.sql("SELECT id FROM location WHERE merchant_id = :m AND lower(name) = lower(:n) ORDER BY id LIMIT 1")
            .param("m", merchantId).param("n", name).query(Long::class.java).optional().orElse(null)

    private fun merchantChanged(v: MerchantView, f: MerchantForm): Boolean =
        differs(f.name, v.name) || differs(f.phone, v.phone) || differs(f.mcc, v.mcc) || differs(f.currencyCode, v.currencyCode) ||
            differs(f.countryCode, v.countryCode) || differs(f.merchantType, v.merchantType) || differs(f.notes, v.notes) ||
            (f.qsrLimit != null && (v.qsrLimit == null || f.qsrLimit.compareTo(v.qsrLimit) != 0))

    private fun locationChanged(v: LocationView, f: LocationForm): Boolean =
        differs(f.address, v.address) || differs(f.city, v.city) || differs(f.state, v.state) || differs(f.postalCode, v.postalCode) ||
            differs(f.timezone, v.timezone) || differs(f.receiptLine1, v.receiptLine1) || differs(f.receiptLine2, v.receiptLine2)

    private fun differs(new: String?, old: String?) = new != null && new != (old ?: "")

    private fun message(e: Exception): String = when (e) {
        is ApiException -> e.message ?: "Error"
        is IllegalArgumentException -> e.message ?: "Invalid value"
        is bg.datecs.tms.applock.AppLockDenied -> e.message ?: "Not allowed"
        else -> {
            log.error("Import row failed", e)
            "Unexpected error – see the server log"
        }
    }

    private fun parsedFrom(line: Int, data: JsonNode): ParsedRow {
        fun map(node: JsonNode?): Map<String, String> =
            node?.properties()?.associate { (k, v) -> k to v.asText() } ?: emptyMap()
        val secrets = map(data.get("secrets")).mapValues { cipher.decrypt(Base64.getDecoder().decode(it.value)) }
        return ParsedRow(line, map(data.get("cells")), map(data.get("fields")), secrets)
    }

    // ---------- четене ----------

    fun list(u: WebUser, page: Int, size: Int): Page<ImportJobView> {
        val scope = u.organizationScope
        val rows = jdbc.sql(
            "$SELECT_JOB WHERE (CAST(:scope AS bigint) IS NULL OR j.organization_id = :scope) ORDER BY j.created_at DESC, j.id DESC LIMIT :limit OFFSET :offset",
        ).param("scope", scope, java.sql.Types.BIGINT).param("limit", size).param("offset", page * size)
            .query { rs, _ -> rs.getLong("total_count") to rs.toJob(null) }.list()
        return Page(rows.map { it.second }, rows.firstOrNull()?.first ?: 0, page, size)
    }

    fun get(u: WebUser, id: Long, withRows: Boolean = true): ImportJobView {
        val job = jdbc.sql("$SELECT_JOB WHERE j.id = :id").param("id", id).query { rs, _ -> rs.toJob(null) }.optional()
            .orElseThrow { notFound("Import not found") }
        if (!u.canSee(job.organization.id)) throw notFound("Import not found")
        if (!withRows) return job
        val rows = jdbc.sql("SELECT line_no, status, item, action, message FROM import_row WHERE job_id = :j ORDER BY line_no")
            .param("j", id).query { rs, _ -> ImportRowView(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)) }.list()
        return job.copy(rows = rows)
    }

    /** Файлът, както е качен, но със *** вместо тайните. */
    fun file(u: WebUser, id: Long): Pair<String, ByteArray> {
        val job = get(u, id, withRows = false)
        val text = jdbc.sql("SELECT file_redacted FROM import_job WHERE id = :id").param("id", id).query(String::class.java).single()
        return job.fileName to ("﻿" + text).toByteArray(Charsets.UTF_8)
    }

    /** Редовете с грешка (при проверката или при прилагането) + колона error – за поправка и ново качване. Без тайни. */
    fun errorsCsv(u: WebUser, id: Long): Pair<String, ByteArray> {
        val job = get(u, id, withRows = false)
        val columns = jdbc.sql("SELECT columns::text FROM import_job WHERE id = :id").param("id", id).query(String::class.java).single()
            .let { Json.mapper.readTree(it).map(JsonNode::asText) }
        val header = header(job.type, columns)
        val rows = jdbc.sql("SELECT line_no, data::text, message FROM import_row WHERE job_id = :j AND status IN ('ERROR', 'FAILED', 'SKIPPED') ORDER BY line_no")
            .param("j", id).query { rs, _ -> Triple(rs.getInt(1), Json.mapper.readTree(rs.getString(2)), rs.getString(3)) }.list()
        val out = rows.map { (line, data, msg) ->
            val cells = data.get("cells")
            val fields = data.get("fields")
            columns.mapIndexed { i, _ ->
                val col = header.columns.entries.firstOrNull { it.value == i }?.key
                val field = header.fields.entries.firstOrNull { it.value == i }?.key
                when {
                    col != null -> cells?.get(col)?.asText()
                    field != null -> fields?.get(field)?.asText()
                    else -> "" // тайните не се връщат
                }
            } + listOf("line $line: $msg")
        }
        return "errors-${job.fileName}" to Csv.write(columns + "error", out)
    }

    fun template(type: ImportType): ByteArray {
        val header = type.columns.map { it.name } + when (type) {
            ImportType.TERMINALS_ASSIGN -> listOf("field:terminalNumber", "secret:TSYS_AUTH_CODE")
            else -> emptyList()
        }
        return Csv.write(header, emptyList())
    }

    private fun java.sql.ResultSet.toJob(rows: List<ImportRowView>?) = ImportJobView(
        id = getLong("id"),
        type = ImportType.valueOf(getString("type")),
        organization = OrganizationRef(getLong("organization_id"), getString("org"), getString("org_type")),
        fileName = getString("file_name"),
        status = getString("status"),
        total = getInt("total"), valid = getInt("valid"), errors = getInt("errors"), applied = getInt("applied"), failed = getInt("failed"),
        createdAt = getObject("created_at", OffsetDateTime::class.java),
        createdBy = getString("created_by_name"),
        finishedAt = getObject("finished_at", OffsetDateTime::class.java),
        finishedBy = getString("finished_by_name"),
        hasSecrets = getBoolean("has_secrets"),
        rows = rows,
    )

    private companion object {
        const val MAX_ROWS = 5_000
        const val MAX_BYTES = 5_000_000
        val FIELD = Regex("^[A-Za-z][A-Za-z0-9_]{0,63}$")
        val SECRET_FIELD_NAMES = SecretKind.entries.map { it.jsonKey.lowercase() }.toSet()
        val ENV_ALIASES = mapOf("PROD" to "PRODUCTION", "DEV" to "DEVELOPMENT", "TEST" to "DEVELOPMENT")
        const val SELECT_JOB = """
            SELECT j.*, o.name AS org, o.type AS org_type, cu.username AS created_by_name, fu.username AS finished_by_name,
                   EXISTS (SELECT 1 FROM jsonb_array_elements_text(j.columns) c WHERE lower(c) LIKE 'secret:%') AS has_secrets,
                   count(*) OVER () AS total_count
            FROM import_job j
                JOIN organization o ON o.id = j.organization_id
                JOIN app_user cu ON cu.id = j.created_by
                LEFT JOIN app_user fu ON fu.id = j.finished_by
        """
    }
}

@RestController
@RequestMapping("/api/imports")
class ImportController(private val imports: ImportService, private val current: CurrentUser) {

    data class TypeInfo(val type: ImportType, val label: String, val description: String, val columns: List<ImportColumn>, val dynamicColumns: String?)

    @GetMapping("/types")
    fun types(): List<TypeInfo> {
        current.require(Permission.IMPORTS)
        return ImportType.entries.map { TypeInfo(it, it.label, it.description, it.columns, it.dynamicColumns) }
    }

    @GetMapping("/templates/{type}")
    fun template(@PathVariable type: ImportType): ResponseEntity<ByteArray> {
        current.require(Permission.IMPORTS)
        return csv("${type.name.lowercase()}-template.csv", imports.template(type))
    }

    @GetMapping
    fun list(@RequestParam(required = false) page: Int?, @RequestParam(required = false) size: Int?) =
        imports.list(current.require(Permission.IMPORTS), (page ?: 0).coerceAtLeast(0), pageSize(size))

    /** Качване и проверка (нищо не се записва). */
    @PostMapping(consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun upload(
        @RequestParam type: ImportType,
        @RequestParam(required = false) organizationId: Long?,
        @RequestParam file: MultipartFile,
        http: HttpServletRequest,
    ) = imports.validate(current.require(Permission.IMPORTS), type, organizationId, file.originalFilename ?: "import.csv", file.bytes, http.remoteAddr)

    @GetMapping("/{id}")
    fun get(@PathVariable id: Long) = imports.get(current.require(Permission.IMPORTS), id)

    @PostMapping("/{id}/apply")
    fun apply(@PathVariable id: Long, @RequestBody(required = false) req: ApplyImportRequest?, http: HttpServletRequest) =
        imports.apply(current.require(Permission.IMPORTS), id, req?.skipErrors ?: false, http.remoteAddr)

    @PostMapping("/{id}/cancel")
    fun cancel(@PathVariable id: Long, http: HttpServletRequest) = imports.cancel(current.require(Permission.IMPORTS), id, http.remoteAddr)

    @GetMapping("/{id}/file")
    fun file(@PathVariable id: Long): ResponseEntity<ByteArray> =
        imports.file(current.require(Permission.IMPORTS), id).let { (name, bytes) -> csv(name, bytes) }

    @GetMapping("/{id}/errors")
    fun errors(@PathVariable id: Long): ResponseEntity<ByteArray> =
        imports.errorsCsv(current.require(Permission.IMPORTS), id).let { (name, bytes) -> csv(name, bytes) }

    private fun csv(name: String, bytes: ByteArray): ResponseEntity<ByteArray> = ResponseEntity.ok()
        .contentType(MediaType("text", "csv", Charsets.UTF_8))
        .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, Charsets.UTF_8).build().toString())
        .body(bytes)
}
