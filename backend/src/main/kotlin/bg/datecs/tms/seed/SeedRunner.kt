package bg.datecs.tms.seed

import bg.datecs.tms.common.Json
import bg.datecs.tms.crypto.SecretCipher
import bg.datecs.tms.pos.SecretKind
import bg.datecs.tms.rkl.RklRepository
import bg.datecs.tms.update.PackageStorage
import com.fasterxml.jackson.module.kotlin.readValue
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.SpringApplication
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Types
import java.time.OffsetDateTime
import kotlin.system.exitProcess

data class SeedData(
    val organizations: List<SeedOrganization> = emptyList(),
    val processorProfiles: List<SeedProfile> = emptyList(),
    val merchants: List<SeedMerchant> = emptyList(),
    val files: List<SeedPackage> = emptyList(),
    val campaigns: List<SeedCampaign> = emptyList(),
    val rkl: List<String> = emptyList(),   // SN-и, за които да се създаде RKL заявка
)

data class SeedOrganization(val name: String, val type: String = "DISTRIBUTOR")

data class SeedProfile(
    val name: String,
    val processor: String,
    val organization: String? = null,
    val fiservProject: String? = null,
    val config: Map<String, Any?> = emptyMap(),
)

data class SeedMerchant(
    val organization: String,
    val mid: String,
    val name: String,
    val phone: String? = null,
    val mcc: String? = null,
    val currencyCode: String? = null,
    val countryCode: String? = null,
    val merchantType: String? = null,
    val qsrLimit: BigDecimal? = null,
    val locations: List<SeedLocation> = emptyList(),
)

data class SeedLocation(
    val name: String,
    val address: String? = null,
    val city: String? = null,
    val state: String? = null,
    val postalCode: String? = null,
    val timezone: String? = null,
    val receiptLine1: String? = null,
    val receiptLine2: String? = null,
    val terminals: List<SeedTerminal> = emptyList(),
)

data class SeedTerminal(
    val sn: String,
    val model: String? = null,
    val processor: String? = null,
    val fiservProject: String? = null,
    val profile: String? = null,
    val tid: String? = null,
    val status: String = "ACTIVE",
    val heartbeatIntervalMin: Int = 15,
    val processorConfig: Map<String, Any?> = emptyMap(),
    /** Ключ = SecretKind (TSYS_AUTH_CODE, TSYS_FACTOR1, TSYS_FACTOR2, FISERV_DID, TSYS_GENKEY). */
    val secrets: Map<String, String> = emptyMap(),
)

data class SeedPackage(
    val appIdentifier: String,
    val version: String,
    val path: String,
    val notes: String? = null,
    val publish: Boolean = true,
)

data class SeedCampaign(
    val name: String,
    val appIdentifier: String,
    val version: String,
    val target: Map<String, Any?>,
    val startsAt: OffsetDateTime? = null,
    val status: String = "ACTIVE",
)

/**
 * Етап 1: терминали и конфигурация се въвеждат през скрипт.
 *   java -jar tms.jar --tms.seed.file=seed.json
 * Повторно пускане обновява записите (upsert по естествени ключове). Приложението спира след въвеждането.
 */
@Component
class SeedRunner(
    private val seeder: Seeder,
    private val context: ApplicationContext,
    @param:Value("\${tms.seed.file:}") private val seedFile: String,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) {
        if (seedFile.isBlank()) return
        val path = Path.of(seedFile).toAbsolutePath()
        log.info("Seeding from {}", path)
        val data: SeedData = Json.mapper.readValue(Files.readString(path))
        seeder.apply(data, path.parent)
        log.info("Seed done")
        exitProcess(SpringApplication.exit(context, { 0 }))
    }
}

@Service
class Seeder(
    private val jdbc: JdbcClient,
    private val cipher: SecretCipher,
    private val storage: PackageStorage,
    private val rkl: RklRepository,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional
    fun apply(data: SeedData, baseDir: Path) {
        val orgIds = data.organizations.associate { it.name to upsertOrganization(it) }.toMutableMap()
        fun orgId(name: String) = orgIds.getOrPut(name) {
            jdbc.sql("SELECT id FROM organization WHERE name = :n").param("n", name).query(Long::class.java)
                .optional().orElseThrow { IllegalArgumentException("Unknown organization $name") }
        }

        val profileIds = data.processorProfiles.associate { p ->
            p.name to upsertProfile(p, p.organization?.let(::orgId))
        }.toMutableMap()
        fun profileId(name: String) = profileIds.getOrPut(name) {
            jdbc.sql("SELECT id FROM processor_profile WHERE name = :n").param("n", name).query(Long::class.java)
                .optional().orElseThrow { IllegalArgumentException("Unknown processor profile $name") }
        }

        for (m in data.merchants) {
            val org = orgId(m.organization)
            val merchantId = upsertMerchant(m, org)
            for (l in m.locations) {
                val locationId = upsertLocation(l, merchantId)
                for (t in l.terminals) upsertTerminal(t, org, locationId, t.profile?.let(::profileId))
            }
        }

        for (f in data.files) {
            val p = baseDir.resolve(f.path).normalize()
            val id = storage.register(p, f.appIdentifier, f.version, f.notes, f.publish)
            log.info("File {} {} -> id {}", f.appIdentifier, f.version, id)
        }

        for (c in data.campaigns) upsertCampaign(c)

        for (sn in data.rkl) {
            val t = jdbc.sql("SELECT id FROM terminal WHERE sn = :sn").param("sn", sn).query(Long::class.java)
                .optional().orElseThrow { IllegalArgumentException("Unknown terminal $sn") }
            log.info("RKL request {} for {}", rkl.create(t, null), sn)
        }
    }

    private fun upsertOrganization(o: SeedOrganization): Long = jdbc.sql(
        """
        INSERT INTO organization (name, type) VALUES (:n, :t)
        ON CONFLICT (name) DO UPDATE SET type = EXCLUDED.type
        RETURNING id
        """,
    ).param("n", o.name).param("t", o.type).query(Long::class.java).single()

    private fun upsertProfile(p: SeedProfile, orgId: Long?): Long {
        rejectSecrets("processorProfiles.${p.name}.config", p.config)
        return jdbc.sql(
            """
            INSERT INTO processor_profile (organization_id, processor, fiserv_project, name, config)
            VALUES (:o, :p, :fp, :n, CAST(:c AS jsonb))
            ON CONFLICT (name) DO UPDATE SET organization_id = EXCLUDED.organization_id, processor = EXCLUDED.processor,
                fiserv_project = EXCLUDED.fiserv_project, config = EXCLUDED.config, updated_at = now()
            RETURNING id
            """,
        )
            .param("o", orgId, Types.BIGINT).param("p", p.processor.uppercase())
            .param("fp", p.fiservProject, Types.VARCHAR).param("n", p.name).param("c", Json.write(p.config))
            .query(Long::class.java).single()
    }

    private fun upsertMerchant(m: SeedMerchant, orgId: Long): Long = jdbc.sql(
        """
        INSERT INTO merchant (organization_id, mid, name, phone, mcc, currency_code, country_code, merchant_type, qsr_limit)
        VALUES (:o, :mid, :n, :ph, :mcc, :cur, :cty, :mt, :qsr)
        ON CONFLICT (organization_id, mid) DO UPDATE SET name = EXCLUDED.name, phone = EXCLUDED.phone, mcc = EXCLUDED.mcc,
            currency_code = EXCLUDED.currency_code, country_code = EXCLUDED.country_code,
            merchant_type = EXCLUDED.merchant_type, qsr_limit = EXCLUDED.qsr_limit, updated_at = now()
        RETURNING id
        """,
    )
        .param("o", orgId).param("mid", m.mid).param("n", m.name)
        .param("ph", m.phone, Types.VARCHAR).param("mcc", m.mcc, Types.VARCHAR)
        .param("cur", m.currencyCode, Types.VARCHAR).param("cty", m.countryCode, Types.VARCHAR)
        .param("mt", m.merchantType, Types.VARCHAR).param("qsr", m.qsrLimit, Types.NUMERIC)
        .query(Long::class.java).single()

    private fun upsertLocation(l: SeedLocation, merchantId: Long): Long = jdbc.sql(
        """
        INSERT INTO location (merchant_id, name, address, city, state, postal_code, timezone, receipt_line1, receipt_line2)
        VALUES (:m, :n, :a, :c, :s, :pc, :tz, :r1, :r2)
        ON CONFLICT (merchant_id, name) DO UPDATE SET address = EXCLUDED.address, city = EXCLUDED.city, state = EXCLUDED.state,
            postal_code = EXCLUDED.postal_code, timezone = EXCLUDED.timezone,
            receipt_line1 = EXCLUDED.receipt_line1, receipt_line2 = EXCLUDED.receipt_line2, updated_at = now()
        RETURNING id
        """,
    )
        .param("m", merchantId).param("n", l.name)
        .param("a", l.address, Types.VARCHAR).param("c", l.city, Types.VARCHAR).param("s", l.state, Types.VARCHAR)
        .param("pc", l.postalCode, Types.VARCHAR).param("tz", l.timezone, Types.VARCHAR)
        .param("r1", l.receiptLine1, Types.VARCHAR).param("r2", l.receiptLine2, Types.VARCHAR)
        .query(Long::class.java).single()

    private fun upsertTerminal(t: SeedTerminal, orgId: Long, locationId: Long, profileId: Long?) {
        rejectSecrets("terminal ${t.sn} processorConfig", t.processorConfig)
        // Моделът влиза в каталога (Администрация → Models), ако още го няма.
        t.model?.trim()?.ifEmpty { null }?.let {
            jdbc.sql("INSERT INTO terminal_model (name, manufacturer) VALUES (:n, 'Datecs') ON CONFLICT DO NOTHING").param("n", it).update()
        }
        val id = jdbc.sql(
            """
            INSERT INTO terminal (sn, organization_id, location_id, processor_profile_id, model, processor, fiserv_project,
                                  tid, processor_config, status, heartbeat_interval_min)
            VALUES (:sn, :o, :l, :p, :model, :proc, :fp, :tid, CAST(:cfg AS jsonb), :st, :hb)
            ON CONFLICT (sn) DO UPDATE SET organization_id = EXCLUDED.organization_id, location_id = EXCLUDED.location_id,
                processor_profile_id = EXCLUDED.processor_profile_id, model = EXCLUDED.model, processor = EXCLUDED.processor,
                fiserv_project = EXCLUDED.fiserv_project, tid = EXCLUDED.tid, processor_config = EXCLUDED.processor_config,
                status = EXCLUDED.status, heartbeat_interval_min = EXCLUDED.heartbeat_interval_min, updated_at = now()
            RETURNING id
            """,
        )
            .param("sn", t.sn).param("o", orgId).param("l", locationId).param("p", profileId, Types.BIGINT)
            .param("model", t.model, Types.VARCHAR).param("proc", t.processor?.uppercase(), Types.VARCHAR)
            .param("fp", t.fiservProject, Types.VARCHAR).param("tid", t.tid, Types.VARCHAR)
            .param("cfg", Json.write(t.processorConfig)).param("st", t.status).param("hb", t.heartbeatIntervalMin)
            .query(Long::class.java).single()

        for ((kind, value) in t.secrets) {
            requireNotNull(SecretKind.of(kind)) { "Unknown secret kind $kind for ${t.sn}" }
            jdbc.sql(
                """
                INSERT INTO terminal_secret (terminal_id, kind, value_encrypted) VALUES (:t, :k, :v)
                ON CONFLICT (terminal_id, kind) DO UPDATE SET value_encrypted = EXCLUDED.value_encrypted, updated_at = now()
                """,
            ).param("t", id).param("k", kind).param("v", cipher.encrypt(value)).update()
        }
    }

    private fun upsertCampaign(c: SeedCampaign) {
        val fileId = jdbc.sql("SELECT id FROM package_file WHERE app_identifier = :a AND version = :v")
            .param("a", c.appIdentifier.uppercase()).param("v", c.version).query(Long::class.java)
            .optional().orElseThrow { IllegalArgumentException("Campaign ${c.name}: unknown file ${c.appIdentifier} ${c.version}") }
        jdbc.sql(
            """
            INSERT INTO campaign (name, package_file_id, target, starts_at, status)
            VALUES (:n, :f, CAST(:t AS jsonb), COALESCE(:s, now()), :st)
            ON CONFLICT (name) DO UPDATE SET package_file_id = EXCLUDED.package_file_id, target = EXCLUDED.target,
                starts_at = EXCLUDED.starts_at, status = EXCLUDED.status, updated_at = now()
            """,
        )
            .param("n", c.name).param("f", fileId).param("t", Json.write(c.target))
            .param("s", c.startsAt, Types.TIMESTAMP_WITH_TIMEZONE).param("st", c.status)
            .update()
    }

    /** Тайните отиват само в secrets (криптирани), никога в JSONB полетата. */
    private fun rejectSecrets(where: String, config: Map<String, Any?>) {
        val secretKeys = SecretKind.entries.map { it.jsonKey.lowercase() }.toSet()
        val bad = config.keys.filter { it.lowercase() in secretKeys }
        require(bad.isEmpty()) { "$where contains secret fields $bad – put them in 'secrets'" }
    }
}
