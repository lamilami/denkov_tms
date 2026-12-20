package bg.datecs.tms

import bg.datecs.tms.crypto.SecretCipher
import bg.datecs.tms.pos.RateLimiter
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import java.nio.file.Files
import java.nio.file.Path

/**
 * Общо за тестовете на договора: истински PostgreSQL 16 (embedded, без Docker), чиста база преди всеки тест
 * и два терминала – TSYS и Fiserv (RDA075).
 */
@SpringBootTest(
    properties = [
        "tms.crypto.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "tms.pos.authorization=Basic dGVzdDp0ZXN0",
        "tms.pos.public-base-url=https://tms.test",
    ],
)
@AutoConfigureMockMvc
abstract class PosTestBase {
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var jdbc: JdbcClient
    @Autowired lateinit var cipher: SecretCipher
    @Autowired lateinit var limiter: RateLimiter

    var tsysId = 0L
    var fiservId = 0L
    var orgId = 0L

    @BeforeEach
    fun resetDatabase() {
        limiter.reset()
        jdbc.sql(
            """
            TRUNCATE organization, app_user, merchant, location, processor_profile, terminal, terminal_secret,
                     terminal_versions, heartbeat, package_file, campaign, terminal_update, rkl_request, app_lock,
                     audit_log, download_token, terminal_report, terminal_model RESTART IDENTITY CASCADE
            """,
        ).update()
        jdbc.sql("INSERT INTO terminal_model (name, manufacturer, device_type) VALUES ('DX8000', 'Datecs', 'ANDROID'), ('DX9000', 'Datecs', 'ANDROID')")
            .update()

        orgId = id("INSERT INTO organization (name, type) VALUES ('Datecs', 'DATECS') RETURNING id")
        val merchant = id(
            """
            INSERT INTO merchant (organization_id, mid, name, phone, mcc, currency_code, country_code, qsr_limit)
            VALUES ($orgId, '887000003193', 'Test Diner', '555-0100', '5812', '840', '840', 25.00) RETURNING id
            """,
        )
        val location = id(
            """
            INSERT INTO location (merchant_id, name, address, city, state, postal_code, timezone, receipt_line1)
            VALUES ($merchant, 'Main', '1 Main St', 'Denver', 'CO', '80202', 'America/Denver', 'Thank you!') RETURNING id
            """,
        )
        val tsysProfile = id(
            """
            INSERT INTO processor_profile (processor, name, config)
            VALUES ('TSYS', 'TSYS default', '{"bin":"999991","agentBank":"000000","agentChain":"111111"}') RETURNING id
            """,
        )
        val fiservProfile = id(
            """
            INSERT INTO processor_profile (processor, fiserv_project, name, config)
            VALUES ('FISERV', 'RDA075', 'Fiserv RDA075',
                    '{"tppId":"RDA075","groupId":"10001","serviceId":"160","datawireUrl":"https://stg.dw.example/sd/srsxml.rc"}') RETURNING id
            """,
        )
        tsysId = id(
            """
            INSERT INTO terminal (sn, organization_id, location_id, processor_profile_id, model, processor, tid, processor_config)
            VALUES ('TSYS0001', $orgId, $location, $tsysProfile, 'DX8000', 'TSYS', '00000001', '{"terminalNumber":"0001"}') RETURNING id
            """,
        )
        fiservId = id(
            """
            INSERT INTO terminal (sn, organization_id, location_id, processor_profile_id, model, processor, fiserv_project, tid)
            VALUES ('FISV0001', $orgId, $location, $fiservProfile, 'DX8000', 'FISERV', 'RDA075', '00000002') RETURNING id
            """,
        )
        secret(tsysId, "TSYS_AUTH_CODE", "AUTH-1234")
        secret(fiservId, "FISERV_DID", "00012345678901234567")
    }

    fun id(sql: String): Long = jdbc.sql(sql).query(Long::class.java).single()

    fun secret(terminalId: Long, kind: String, value: String) {
        jdbc.sql("INSERT INTO terminal_secret (terminal_id, kind, value_encrypted) VALUES (:t, :k, :v)")
            .param("t", terminalId).param("k", kind).param("v", cipher.encrypt(value)).update()
    }

    fun fixture(name: String): String = ClassPathResource("contract/$name").getContentAsString(Charsets.UTF_8)

    fun withSn(json: String, sn: String) = json.replace("\"__SN__\"", "\"$sn\"")

    companion object {
        const val AUTH = "Basic dGVzdDp0ZXN0"
        const val API = "/sxtms/online/tms/v2"

        private val pg: EmbeddedPostgres by lazy { EmbeddedPostgres.builder().start() }

        val storageDir: Path by lazy { Files.createTempDirectory("tms-files") }

        @JvmStatic
        @DynamicPropertySource
        fun datasource(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { pg.getJdbcUrl("postgres", "postgres") }
            registry.add("spring.datasource.username") { "postgres" }
            registry.add("spring.datasource.password") { "postgres" }
            registry.add("tms.storage.dir") { storageDir.toString() }
        }
    }
}
