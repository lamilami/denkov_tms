package bg.datecs.tms.terminal

import bg.datecs.tms.common.text
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.sql.ResultSet
import java.sql.Types

data class MerchantInfo(
    val mid: String,
    val name: String,
    val phone: String?,
    val mcc: String?,
    val currencyCode: String?,
    val countryCode: String?,
    val merchantType: String?,
    val qsrLimit: BigDecimal?,
    val locationName: String,
    val address: String?,
    val city: String?,
    val state: String?,
    val postalCode: String?,
    val timezone: String?,
    val receiptLine1: String?,
    val receiptLine2: String?,
)

/** Всичко за един терминал, нужно на POS API-то, с една заявка. */
data class TerminalContext(
    val id: Long,
    val sn: String,
    val organizationId: Long,
    val model: String?,
    val processor: String?,
    val fiservProject: String?,
    val tid: String?,
    val status: String,
    val heartbeatIntervalMin: Int,
    val terminalConfigJson: String?,
    val profileConfigJson: String?,
    val profileProcessor: String?,
    val environment: String = "PRODUCTION",
    val merchant: MerchantInfo?,
) {
    val effectiveProcessor: String? get() = (processor ?: profileProcessor)?.uppercase()
}

enum class TerminalStatus {
    IN_STOCK, IN_REPAIR, DAMAGED, ACTIVE, BLOCKED, RETIRED;

    companion object {
        /** В склада или в ремонт – терминалът не е при мърчант (NYAS). */
        val WAREHOUSE = setOf(IN_STOCK.name, IN_REPAIR.name)

        /** Извън употреба – TMS не го познава (INVT). */
        val OUT_OF_SERVICE = setOf(DAMAGED.name, RETIRED.name)
    }
}

/** Версиите, които терминалът докладва в checkVer / saveHB (обект versions). */
data class ReportedVersions(
    val apk: String? = null,
    val app: String? = null,
    val firmware: String? = null,
    val android: String? = null,
    val pinpad: String? = null,
    val cemv: String? = null,
    val clemv: String? = null,
    val cpakey: String? = null,
    val clakey: String? = null,
) {
    /** Версията, с която се сравнява файл с даден appIdentifier. */
    fun forApp(appIdentifier: String): String? = when (appIdentifier.uppercase()) {
        "APK" -> apk
        "FR" -> firmware
        "PINPAD" -> pinpad
        "CEMV" -> cemv
        "CLEMV" -> clemv
        "CPAKEY" -> cpakey
        "CLAKEY" -> clakey
        else -> null
    }

    /** Липсващите полета се допълват от последно известните. */
    fun orElse(stored: ReportedVersions): ReportedVersions = ReportedVersions(
        apk ?: stored.apk, app ?: stored.app, firmware ?: stored.firmware, android ?: stored.android,
        pinpad ?: stored.pinpad, cemv ?: stored.cemv, clemv ?: stored.clemv, cpakey ?: stored.cpakey, clakey ?: stored.clakey,
    )

    companion object {
        // TODO(V1.5): сверка на имената на полетата в versions с официалния документ и datecs_tms.
        fun from(node: JsonNode?): ReportedVersions = if (node == null) ReportedVersions() else ReportedVersions(
            apk = node.text("apk", "apkVer", "apkVersion"),
            app = node.text("app", "appVer", "appVersion"),
            firmware = node.text("firmware", "fr", "fw", "fwVer", "firmwareVersion"),
            android = node.text("android", "os", "androidVer", "osVersion"),
            pinpad = node.text("pinpad", "pinpadVer", "pinpadApp"),
            cemv = node.text("cemv", "cemvVer"),
            clemv = node.text("clemv", "clemvVer"),
            cpakey = node.text("cpakey", "cpakeyVer"),
            clakey = node.text("clakey", "clakeyVer"),
        )
    }
}

@Repository
class TerminalRepository(private val jdbc: JdbcClient) {

    fun findBySn(sn: String): TerminalContext? =
        jdbc.sql(SELECT_CONTEXT).param("sn", sn).query { rs, _ -> mapContext(rs) }.optional().orElse(null)

    fun secrets(terminalId: Long): Map<String, ByteArray> =
        jdbc.sql("SELECT kind, value_encrypted FROM terminal_secret WHERE terminal_id = :t")
            .param("t", terminalId)
            .query { rs, _ -> rs.getString(1) to rs.getBytes(2) }
            .list().toMap()

    fun putSecret(terminalId: Long, kind: String, encrypted: ByteArray) {
        jdbc.sql(
            """
            INSERT INTO terminal_secret (terminal_id, kind, value_encrypted, updated_at)
            VALUES (:t, :k, :v, now())
            ON CONFLICT (terminal_id, kind) DO UPDATE SET value_encrypted = EXCLUDED.value_encrypted, updated_at = now()
            """,
        ).param("t", terminalId).param("k", kind).param("v", encrypted).update()
    }

    fun touch(terminalId: Long, ip: String?) {
        jdbc.sql("UPDATE terminal SET last_seen_at = now(), last_ip = :ip WHERE id = :t")
            .param("t", terminalId).param("ip", ip, Types.VARCHAR).update()
    }

    fun storedVersions(terminalId: Long): ReportedVersions =
        jdbc.sql("SELECT apk, app, firmware, android, pinpad, cemv, clemv, cpakey, clakey FROM terminal_versions WHERE terminal_id = :t")
            .param("t", terminalId)
            .query { rs, _ ->
                ReportedVersions(
                    rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                    rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9),
                )
            }
            .optional().orElse(ReportedVersions())

    /** Записва само докладваните полета; липсващите остават каквито са. */
    fun saveVersions(terminalId: Long, v: ReportedVersions) {
        if (v == ReportedVersions()) return
        jdbc.sql(
            """
            INSERT INTO terminal_versions (terminal_id, apk, app, firmware, android, pinpad, cemv, clemv, cpakey, clakey, updated_at)
            VALUES (:t, :apk, :app, :fw, :android, :pinpad, :cemv, :clemv, :cpakey, :clakey, now())
            ON CONFLICT (terminal_id) DO UPDATE SET
                apk = COALESCE(EXCLUDED.apk, terminal_versions.apk),
                app = COALESCE(EXCLUDED.app, terminal_versions.app),
                firmware = COALESCE(EXCLUDED.firmware, terminal_versions.firmware),
                android = COALESCE(EXCLUDED.android, terminal_versions.android),
                pinpad = COALESCE(EXCLUDED.pinpad, terminal_versions.pinpad),
                cemv = COALESCE(EXCLUDED.cemv, terminal_versions.cemv),
                clemv = COALESCE(EXCLUDED.clemv, terminal_versions.clemv),
                cpakey = COALESCE(EXCLUDED.cpakey, terminal_versions.cpakey),
                clakey = COALESCE(EXCLUDED.clakey, terminal_versions.clakey),
                updated_at = now()
            """,
        )
            .param("t", terminalId)
            .param("apk", v.apk, Types.VARCHAR)
            .param("app", v.app, Types.VARCHAR)
            .param("fw", v.firmware, Types.VARCHAR)
            .param("android", v.android, Types.VARCHAR)
            .param("pinpad", v.pinpad, Types.VARCHAR)
            .param("cemv", v.cemv, Types.VARCHAR)
            .param("clemv", v.clemv, Types.VARCHAR)
            .param("cpakey", v.cpakey, Types.VARCHAR)
            .param("clakey", v.clakey, Types.VARCHAR)
            .update()
    }

    private fun mapContext(rs: ResultSet): TerminalContext {
        val merchantId = rs.getObject("m_id")
        val merchant = if (merchantId == null) null else MerchantInfo(
            mid = rs.getString("mid"),
            name = rs.getString("m_name"),
            phone = rs.getString("phone"),
            mcc = rs.getString("mcc"),
            currencyCode = rs.getString("currency_code"),
            countryCode = rs.getString("country_code"),
            merchantType = rs.getString("merchant_type"),
            qsrLimit = rs.getBigDecimal("qsr_limit"),
            locationName = rs.getString("l_name"),
            address = rs.getString("address"),
            city = rs.getString("city"),
            state = rs.getString("state"),
            postalCode = rs.getString("postal_code"),
            timezone = rs.getString("timezone"),
            receiptLine1 = rs.getString("receipt_line1"),
            receiptLine2 = rs.getString("receipt_line2"),
        )
        return TerminalContext(
            id = rs.getLong("id"),
            sn = rs.getString("sn"),
            organizationId = rs.getLong("organization_id"),
            model = rs.getString("model"),
            processor = rs.getString("processor"),
            fiservProject = rs.getString("fiserv_project"),
            tid = rs.getString("tid"),
            status = rs.getString("status"),
            heartbeatIntervalMin = rs.getInt("heartbeat_interval_min"),
            terminalConfigJson = rs.getString("t_cfg"),
            profileConfigJson = rs.getString("p_cfg"),
            profileProcessor = rs.getString("p_processor"),
            environment = rs.getString("environment"),
            merchant = merchant,
        )
    }

    private companion object {
        const val SELECT_CONTEXT = """
            SELECT t.id, t.sn, t.organization_id, t.model, t.processor, t.fiserv_project, t.tid, t.status, t.environment,
                   t.heartbeat_interval_min, t.processor_config::text AS t_cfg,
                   p.config::text AS p_cfg, p.processor AS p_processor,
                   m.id AS m_id, m.mid, m.name AS m_name, m.phone, m.mcc, m.currency_code, m.country_code,
                   m.merchant_type, m.qsr_limit,
                   l.name AS l_name, l.address, l.city, l.state, l.postal_code, l.timezone,
                   l.receipt_line1, l.receipt_line2
            FROM terminal t
                     LEFT JOIN location l ON l.id = t.location_id
                     LEFT JOIN merchant m ON m.id = l.merchant_id
                     LEFT JOIN processor_profile p ON p.id = t.processor_profile_id
            WHERE t.sn = :sn
        """
    }
}
