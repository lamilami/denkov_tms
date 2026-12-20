package bg.datecs.tms.local

import bg.datecs.tms.seed.SeedData
import bg.datecs.tms.update.PackageStorage
import bg.datecs.tms.seed.SeedLocation
import bg.datecs.tms.seed.SeedMerchant
import bg.datecs.tms.seed.SeedOrganization
import bg.datecs.tms.seed.SeedProfile
import bg.datecs.tms.seed.SeedTerminal
import bg.datecs.tms.seed.Seeder
import com.zaxxer.hikari.HikariDataSource
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.core.annotation.Order
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import javax.sql.DataSource

/**
 * Профил local: вграден PostgreSQL 16 (същият като в тестовете), данните остават в tms.local.pg-dir.
 * Библиотеката е само в bootRun (developmentOnly) – не влиза в tms.jar.
 */
@Configuration
@Profile("local")
class LocalDatabaseConfig {
    private val log = LoggerFactory.getLogger(javaClass)

    @Bean(destroyMethod = "close")
    fun embeddedPostgres(
        @Value("\${tms.local.pg-dir}") dir: String,
        @Value("\${tms.local.pg-port}") port: Int,
    ): EmbeddedPostgres {
        val path = Path.of(dir).toAbsolutePath()
        Files.createDirectories(path)
        log.info("Local PostgreSQL 16 in {} on port {}", path, port)
        return EmbeddedPostgres.builder()
            .setDataDirectory(path)
            .setCleanDataDirectory(false)
            .setPort(port)
            .start()
    }

    @Bean
    fun dataSource(pg: EmbeddedPostgres): DataSource = HikariDataSource().apply {
        jdbcUrl = pg.getJdbcUrl("postgres", "postgres")
        username = "postgres"
        password = "postgres"
        maximumPoolSize = 10
    }
}

/** Демо данни при празна база: 2 организации, мърчанти, ~70 терминала, по един потребител за всяка роля. */
@Component
@Profile("local")
@Order(10)
class LocalDemoData(
    private val jdbc: JdbcClient,
    private val seeder: Seeder,
    private val encoder: PasswordEncoder,
    private val storage: PackageStorage,
    @param:Value("\${tms.local.demo-password}") private val demoPassword: String,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional
    override fun run(args: ApplicationArguments) {
        // Каталог с модели (Администрация → Models) – и за вече създадена демо база.
        jdbc.sql("INSERT INTO terminal_model (name, manufacturer) VALUES ('DX8000', 'Datecs'), ('DX9000', 'Datecs') ON CONFLICT DO NOTHING").update()
        val users = jdbc.sql("SELECT count(*) FROM app_user").query(Long::class.java).single()
        if (users > 0) {
            ensureStock()
            ensureUpdates()
            refreshDemoActivity()
            return
        }

        seeder.apply(demoSeed(), Path.of("."))
        ensureStock()
        ensureUpdates()
        val datecs = org("Datecs")
        val dist = org("Demo Distributor")
        val demoUsers = listOf(
            Triple("admin", "ADMIN", datecs),
            Triple("fileop", "FILE_OPERATOR", datecs),
            Triple("support", "SUPPORT", datecs),
            Triple("dist.manager", "MERCHANT_MANAGER", dist),
            Triple("dist.support", "SUPPORT", dist),
            Triple("viewer", "VIEWER", dist),
        )
        val hash = encoder.encode(demoPassword)
        for ((name, role, org) in demoUsers) {
            jdbc.sql("INSERT INTO app_user (organization_id, username, email, password_hash, role) VALUES (:o, :u, :e, :h, :r)")
                .param("o", org).param("u", name).param("e", "$name@example.test").param("h", hash).param("r", role).update()
        }
        simulateActivity()
        log.warn(
            "\n\n  LOCAL DEMO USERS (password '{}'): {}\n  admin and support users set up TOTP (QR code) at first sign-in.\n",
            demoPassword, demoUsers.joinToString { "${it.first} (${it.second})" },
        )
    }

    private fun org(name: String) = jdbc.sql("SELECT id FROM organization WHERE name = :n").param("n", name).query(Long::class.java).single()

    /**
     * Демо терминалите „живеят“ при всеки старт: нов последен контакт (част онлайн, част офлайн) и нов heartbeat –
     * няколко със слаба батерия. Само в профила local.
     */
    private fun refreshDemoActivity() {
        jdbc.sql(
            """
            UPDATE terminal SET last_seen_at = now() - make_interval(mins => ((id % 7) * 9)::int)
            WHERE sn LIKE 'DEMO%' AND status = 'ACTIVE' AND id % 5 <> 0
            """,
        ).update()
        jdbc.sql(
            """
            INSERT INTO heartbeat (terminal_id, received_at, battery, charging, comm_type, last_stan, last_txn_at, payload_hash, payload)
            SELECT t.id, t.last_seen_at, CASE WHEN t.id % 11 = 0 THEN 9 + (t.id % 7) ELSE 60 + (t.id % 40) END, t.id % 4 = 0,
                   CASE WHEN t.id % 2 = 0 THEN 'WIFI' ELSE 'LTE' END, lpad(((t.id * 37) % 999999)::text, 6, '0'),
                   t.last_seen_at - interval '7 minutes', md5(t.id || '-' || now()::text), '{"demo":true}'::jsonb
            FROM terminal t
            WHERE t.sn LIKE 'DEMO%' AND t.status = 'ACTIVE' AND t.last_seen_at > now() - interval '1 hour'
            """,
        ).update()
    }

    /**
     * Демо файлове и кампания (и за вече създадена демо база): публикуван APK 17.2.0, чернова на фърмуер само за DX9000
     * и пилотна кампания за Demo Distributor с напредък – обновени, един с грешка, предложени, чакащи.
     */
    private fun ensureUpdates() {
        val exists = jdbc.sql("SELECT count(*) FROM package_file").query(Long::class.java).single()
        if (exists > 0) return
        fun demoFile(app: String, version: String, publish: Boolean, models: List<String>): Long {
            val tmp = Files.createTempFile("demo-$app", ".bin")
            try {
                Files.writeString(tmp, "Denkov TMS demo $app $version – not a real build")
                return storage.register(tmp, app, version, "Local demo file", publish, models = models, originalName = "$app-$version.bin")
            } finally {
                Files.deleteIfExists(tmp)
            }
        }
        val apk = demoFile("APK", "17.2.0", publish = true, models = emptyList())
        demoFile("FR", "1.0.9", publish = false, models = listOf("DX9000"))
        val dist = org("Demo Distributor")
        val campaign = jdbc.sql(
            """
            INSERT INTO campaign (name, package_file_id, target, starts_at, status, priority, notes)
            VALUES ('APK 17.2.0 pilot', :f, CAST(:t AS jsonb), now() - interval '2 days', 'ACTIVE', 2, 'Local demo campaign')
            RETURNING id
            """,
        ).param("f", apk).param("t", """{"organizationIds":[$dist]}""").query(Long::class.java).single()
        // Напредък: по SN – част обновени, един с грешка, част предложени; останалите чакат.
        jdbc.sql(
            """
            INSERT INTO terminal_update (campaign_id, terminal_id, state, offered_at, downloaded_at, finished_at, up_duration, description)
            SELECT :c, t.id,
                   CASE WHEN t.id % 7 = 0 THEN 'FAIL' WHEN t.id % 3 = 0 THEN 'OFFERED' ELSE 'SUCC' END,
                   now() - interval '1 day',
                   CASE WHEN t.id % 3 = 0 AND t.id % 7 <> 0 THEN NULL ELSE now() - interval '20 hours' END,
                   CASE WHEN t.id % 3 = 0 AND t.id % 7 <> 0 THEN NULL ELSE now() - interval '19 hours' END,
                   CASE WHEN t.id % 3 = 0 AND t.id % 7 <> 0 THEN NULL ELSE 95 END,
                   CASE WHEN t.id % 7 = 0 THEN 'Install failed: not enough storage' END
            FROM terminal t
            WHERE t.organization_id = :o AND t.status = 'ACTIVE' AND t.sn LIKE 'DEMO%' AND t.id % 2 = 0
            """,
        ).param("c", campaign).param("o", dist).update()
        jdbc.sql(
            "UPDATE terminal_versions v SET apk = '17.2.0' FROM terminal_update tu WHERE tu.terminal_id = v.terminal_id AND tu.campaign_id = :c AND tu.state = 'SUCC'",
        ).param("c", campaign).update()
        log.info("Local demo: demo files and a pilot campaign added")
    }

    /** Демо терминали в склада (и за вече създадена демо база): 6 на Datecs, 4 на дистрибутора, 1 в ремонт. */
    private fun ensureStock() {
        val exists = jdbc.sql("SELECT count(*) FROM terminal WHERE sn LIKE 'STOCK%'").query(Long::class.java).single()
        if (exists > 0) return
        val datecs = org("Datecs")
        val dist = org("Demo Distributor")
        val rows = (1..6).map { Triple("STOCK%04d".format(it), datecs, if (it == 6) "IN_REPAIR" else "IN_STOCK") } +
            (7..10).map { Triple("STOCK%04d".format(it), dist, "IN_STOCK") }
        for ((sn, org, status) in rows) {
            jdbc.sql(
                """
                INSERT INTO terminal (sn, organization_id, model, status, purchase_order, environment)
                VALUES (:sn, :o, :m, :s, :po, :env)
                """,
            ).param("sn", sn).param("o", org).param("m", if (sn.endsWith("5")) "DX9000" else "DX8000").param("s", status)
                .param("po", if (org == datecs) "PO-2026-118" else "PO-2026-121")
                .param("env", if (sn.endsWith("4")) "DEVELOPMENT" else "PRODUCTION").update()
        }
        log.info("Local demo: {} terminals added to stock", rows.size)
    }

    /** Последен контакт, версии и heartbeat за част от терминалите – за да има онлайн/офлайн и история. */
    private fun simulateActivity() {
        jdbc.sql(
            """
            UPDATE terminal SET last_seen_at = now() - make_interval(mins => ((id % 7) * 9)::int), last_ip = '192.168.1.' || (20 + id)
            WHERE id % 5 <> 0
            """,
        ).update()
        jdbc.sql(
            """
            INSERT INTO terminal_versions (terminal_id, apk, app, firmware, android)
            SELECT id, CASE WHEN id % 3 = 0 THEN '17.0.0' ELSE '17.1.2' END, '17.1.2',
                   CASE WHEN id % 4 = 0 THEN '1.0.5' ELSE '1.0.7' END, '10'
            FROM terminal WHERE last_seen_at IS NOT NULL
            """,
        ).update()
        jdbc.sql(
            """
            INSERT INTO heartbeat (terminal_id, received_at, battery, charging, comm_type, last_stan, last_txn_at, payload_hash, payload)
            SELECT t.id, t.last_seen_at - make_interval(mins => g * 15), 95 - g * 3, g % 3 = 0,
                   CASE WHEN t.id % 2 = 0 THEN 'WIFI' ELSE 'LTE' END, lpad((1000 + g)::text, 6, '0'),
                   t.last_seen_at - make_interval(mins => g * 15 + 4), md5(t.id || '-' || g), '{"demo":true}'::jsonb
            FROM terminal t CROSS JOIN generate_series(0, 11) g
            WHERE t.last_seen_at IS NOT NULL AND t.last_seen_at - make_interval(mins => g * 15) >= (date_trunc('month', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC')
            """,
        ).update()
    }

    private fun demoSeed(): SeedData {
        fun tsys(sn: String, tid: String, status: String = "ACTIVE") = SeedTerminal(
            sn = sn, model = "DX8000", processor = "TSYS", profile = "TSYS default", tid = tid, status = status,
            processorConfig = mapOf("terminalNumber" to tid.takeLast(4)),
            secrets = mapOf("TSYS_AUTH_CODE" to "AUTH-$sn", "TSYS_FACTOR1" to "F1-$sn", "TSYS_FACTOR2" to "F2-$sn"),
        )
        fun fiserv(sn: String, tid: String) = SeedTerminal(
            sn = sn, model = "DX8000", processor = "FISERV", fiservProject = "RDA075", profile = "Fiserv RDA075", tid = tid,
            secrets = mapOf("FISERV_DID" to "000123456789012${sn.takeLast(5)}"),
        )
        val many = (1..60).map { i ->
            val sn = "DEMO%04d".format(i)
            if (i % 3 == 0) fiserv(sn, "%08d".format(100 + i)) else tsys(sn, "%08d".format(100 + i), if (i == 7) "BLOCKED" else "ACTIVE")
        }
        return SeedData(
            organizations = listOf(SeedOrganization("Datecs", "DATECS"), SeedOrganization("Demo Distributor", "DISTRIBUTOR")),
            processorProfiles = listOf(
                SeedProfile("TSYS default", "TSYS", config = mapOf("bin" to "999991", "agentBank" to "000000", "agentChain" to "111111")),
                SeedProfile(
                    "Fiserv RDA075", "FISERV", fiservProject = "RDA075",
                    config = mapOf("tppId" to "RDA075", "groupId" to "10001", "serviceId" to "160", "datawireUrl" to "https://stg.dw.example/sd/srsxml.rc"),
                ),
            ),
            merchants = listOf(
                SeedMerchant(
                    "Datecs", "887000003193", "Datecs Test Diner", phone = "555-0100", mcc = "5812", currencyCode = "840",
                    countryCode = "840", qsrLimit = BigDecimal("25.00"),
                    locations = listOf(
                        SeedLocation(
                            "Office", "1 Main St", "Denver", "CO", "80202", "America/Denver", "Thank you!",
                            terminals = listOf(tsys("TSYS0001", "00000001"), fiserv("FISV0001", "00000002")),
                        ),
                    ),
                ),
                SeedMerchant(
                    "Demo Distributor", "887000009999", "Corner Cafe", phone = "555-0199", mcc = "5814", currencyCode = "840",
                    countryCode = "840", qsrLimit = BigDecimal("50.00"),
                    locations = listOf(SeedLocation("Downtown", "200 Market St", "Austin", "TX", "78701", "America/Chicago", terminals = many)),
                ),
            ),
        )
    }
}
