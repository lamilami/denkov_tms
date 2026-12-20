package bg.datecs.tms

import bg.datecs.tms.applock.AppLockDenied
import bg.datecs.tms.applock.AppLockHash
import bg.datecs.tms.applock.TemporaryPasswordGenerator
import bg.datecs.tms.applock.TemporaryPasswordService
import bg.datecs.tms.pos.HeartbeatReply
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.post
import java.util.HexFormat

/** App Lock – tms-app-lock-backend-spec.md, draft 2. */
class AppLockTest : PosTestBase() {
    @Autowired lateinit var temp: TemporaryPasswordService

    private val mapper = jacksonObjectMapper()
    private val hex = HexFormat.of()

    // ---------- помощни ----------

    private fun post(path: String, body: String): String {
        val r = mvc.post(path) {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }.andReturn()
        assertThat(r.response.status).isEqualTo(200)
        return r.response.contentAsString
    }

    private fun checkVer(sn: String): JsonNode =
        mapper.readTree(post("$API/$sn/checkVer", withSn(fixture("checkVer.json"), sn)))

    private fun setPassword(sn: String, password: String, baseVersion: Int, bodySn: String = sn): JsonNode {
        val h = AppLockHash.create(password)
        return setHash(sn, h, baseVersion, bodySn)
    }

    private fun setHash(sn: String, h: AppLockHash.Hashed, baseVersion: Int, bodySn: String = sn): JsonNode =
        mapper.readTree(
            post(
                "$API/$sn/appLock",
                """
                {"terminal":{"serialNumber":"$bodySn","merchantId":"887000003193","terminalId":"00000001","processor":"TSYS","model":"DX8000"},
                 "appLock":{"hash":"${h.hash}","salt":"${h.salt}","iterations":${h.iterations},"baseVersion":$baseVersion}}
                """,
            ),
        )

    private fun saveHb(sn: String, extra: String): List<String> =
        post("$API/saveHB", """{"terminal":{"serialNumber":"$sn"},"versions":{"apkVersion":"17.0.0"$extra}}""")
            .split(HeartbeatReply.GS)

    private fun user(role: String, org: Long = orgId): Long =
        id("INSERT INTO app_user (organization_id, username, password_hash, role) VALUES ($org, '${role.lowercase()}$org', 'x', '$role') RETURNING id")

    private fun matches(lock: JsonNode, password: String): Boolean =
        hex.formatHex(AppLockHash.derive(password, hex.parseHex(lock["salt"].asText()), lock["iterations"].asInt())) == lock["hash"].asText()

    // ---------- хеш и генератор ----------

    @Test
    fun `PBKDF2-HMAC-SHA256 matches the RFC 7914 test vector`() {
        val dk = AppLockHash.derive("passwd", "salt".toByteArray(), 1, 64)
        assertThat(hex.formatHex(dk)).isEqualTo(
            "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc" +
                "49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783",
        )
        val h = AppLockHash.create("1234")
        assertThat(h.hash).hasSize(64)
        assertThat(h.salt).hasSize(32)
        assertThat(h.iterations).isEqualTo(100_000)
    }

    @Test
    fun `temporary password is 8 chars without 0, O, 1, I`() {
        repeat(200) {
            val p = TemporaryPasswordGenerator.generate()
            assertThat(p).hasSize(8).matches("^[2-9A-HJ-NP-Z]{8}$")
        }
    }

    // ---------- терминал ----------

    @Test
    fun `first password from the terminal, then checkVer returns appLock with numeric types`() {
        assertThat(checkVer("TSYS0001").has("appLock")).isFalse()

        val r = setPassword("TSYS0001", "4711", 0)
        assertThat(r["retCode"].asText()).isEqualTo("SUCC")
        assertThat(r["retMsg"].asText()).isEqualTo("Password updated.")
        assertThat(r["appLock"]["version"].asInt()).isEqualTo(1)

        val lock = checkVer("TSYS0001")["appLock"]
        assertThat(lock["version"].isInt).isTrue()
        assertThat(lock["iterations"].isInt).isTrue()
        assertThat(lock["mustChange"].isBoolean).isTrue()
        assertThat(lock["mustChange"].booleanValue()).isFalse()
        assertThat(lock["version"].asInt()).isEqualTo(1)
        assertThat(matches(lock, "4711")).isTrue()
        // Другият терминал не вижда паролата.
        assertThat(checkVer("FISV0001").has("appLock")).isFalse()
    }

    @Test
    fun `wrong baseVersion gives VERSION_CONFLICT with the current appLock, a retried request is idempotent`() {
        val h = AppLockHash.create("1111")
        assertThat(setHash("TSYS0001", h, 0)["appLock"]["version"].asInt()).isEqualTo(1)
        // Отговорът се е изгубил – терминалът праща същото отново.
        val retry = setHash("TSYS0001", h, 0)
        assertThat(retry["retCode"].asText()).isEqualTo("SUCC")
        assertThat(retry["appLock"]["version"].asInt()).isEqualTo(1)

        val conflict = setPassword("TSYS0001", "2222", 5)
        assertThat(conflict["retCode"].asText()).isEqualTo("VERSION_CONFLICT")
        assertThat(conflict["appLock"]["version"].asInt()).isEqualTo(1)
        assertThat(conflict["appLock"]["hash"].asText()).isEqualTo(h.hash)

        assertThat(setPassword("TSYS0001", "2222", 1)["appLock"]["version"].asInt()).isEqualTo(2)
    }

    @Test
    fun `appLock POST rejects SN mismatch, bad fields, unknown and blocked terminals`() {
        assertThat(setPassword("TSYS0001", "1", 0, bodySn = "FISV0001")["retCode"].asText()).isEqualTo("FAIL")
        assertThat(setPassword("NOPE0001", "1", 0)["retCode"].asText()).isEqualTo("INVT")
        assertThat(setHash("TSYS0001", AppLockHash.Hashed("abc", "00".repeat(16), 100_000), 0)["retCode"].asText()).isEqualTo("FAIL")
        assertThat(setHash("TSYS0001", AppLockHash.create("x").copy(iterations = 1000), 0)["retCode"].asText()).isEqualTo("FAIL")

        jdbc.sql("UPDATE terminal SET status = 'BLOCKED' WHERE id = $tsysId").update()
        val blocked = setPassword("TSYS0001", "1", 0)
        assertThat(blocked["retCode"].asText()).isEqualTo("BLOCKED")
        assertThat(blocked.has("appLock")).isFalse()
    }

    @Test
    fun `appLock comes with NCAV but not with BLOCKED`() {
        setPassword("TSYS0001", "4711", 0)
        jdbc.sql("UPDATE terminal SET processor_profile_id = NULL, processor_config = '{}' WHERE id = $tsysId").update()
        val ncav = checkVer("TSYS0001")
        assertThat(ncav["retCode"].asText()).isEqualTo("NCAV")
        assertThat(ncav["appLock"]["version"].asInt()).isEqualTo(1)

        jdbc.sql("UPDATE terminal SET status = 'BLOCKED' WHERE id = $tsysId").update()
        assertThat(checkVer("TSYS0001").has("appLock")).isFalse()
    }

    // ---------- временна парола ----------

    @Test
    fun `temporary password - mustChange, audit without the password, terminal change clears it`() {
        setPassword("TSYS0001", "4711", 0)
        val support = user("SUPPORT")
        val issued = temp.issue(tsysId, support, "Merchant forgot the password, caller verified", "10.0.0.5")
        assertThat(issued.version).isEqualTo(2)

        val lock = checkVer("TSYS0001")["appLock"]
        assertThat(lock["mustChange"].booleanValue()).isTrue()
        assertThat(lock["version"].asInt()).isEqualTo(2)
        assertThat(matches(lock, issued.password)).isTrue()

        val status = temp.status(tsysId)
        assertThat(status.mustChange).isTrue()
        assertThat(status.updatedBy).isEqualTo("support$orgId")

        val audit = jdbc.sql("SELECT action, reason, new_value::text, user_id FROM audit_log")
            .query { rs, _ -> listOf(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4)) }.single()
        assertThat(audit[0]).isEqualTo("APP_LOCK_TEMP_PASSWORD")
        assertThat(audit[1]).isEqualTo("Merchant forgot the password, caller verified")
        assertThat(audit[2] as String).contains("TSYS0001", "887000003193").doesNotContain(issued.password)
        assertThat(audit[3]).isEqualTo(support)

        // Терминалът е сменил паролата офлайн с baseVersion 1 – вече е остаряла.
        assertThat(setPassword("TSYS0001", "9999", 1)["retCode"].asText()).isEqualTo("VERSION_CONFLICT")
        // След синхронизация с временната паролата се сменя.
        assertThat(setPassword("TSYS0001", "9999", 2)["appLock"]["version"].asInt()).isEqualTo(3)
        val after = temp.status(tsysId)
        assertThat(after.mustChange).isFalse()
        assertThat(after.updatedBy).isEqualTo("TERMINAL")
    }

    @Test
    fun `only ADMIN and SUPPORT may issue, distributors only for their own terminals, reason is required`() {
        assertThatThrownBy { temp.issue(tsysId, user("VIEWER"), "x", null) }.isInstanceOf(AppLockDenied::class.java)
        val distributor = id("INSERT INTO organization (name, type) VALUES ('Dist', 'DISTRIBUTOR') RETURNING id")
        assertThatThrownBy { temp.issue(tsysId, user("SUPPORT", distributor), "x", null) }.isInstanceOf(AppLockDenied::class.java)
        assertThatThrownBy { temp.issue(tsysId, user("ADMIN"), " ", null) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(temp.status(tsysId).passwordSet).isFalse()
    }

    @Test
    fun `expired temporary password restores the previous hash with a higher version`() {
        val h = AppLockHash.create("4711")
        setHash("TSYS0001", h, 0)
        val admin = user("ADMIN")
        temp.issue(tsysId, admin, "first call", null)
        temp.issue(tsysId, admin, "second call", null) // втората пази първоначалния хеш като предишен
        jdbc.sql("UPDATE app_lock SET temp_expires_at = now() - interval '1 minute' WHERE terminal_id = $tsysId").update()

        val lock = checkVer("TSYS0001")["appLock"]
        assertThat(lock["hash"].asText()).isEqualTo(h.hash)
        assertThat(lock["version"].asInt()).isEqualTo(4)
        assertThat(lock["mustChange"].booleanValue()).isFalse()
    }

    // ---------- saveHB ----------

    @Test
    fun `saveHB - older appLockVersion gives UAY, events are stored once`() {
        setPassword("TSYS0001", "4711", 0)
        assertThat(saveHb("TSYS0001", ""","appLockVersion":1""")[0]).isEqualTo(HeartbeatReply.OK)
        assertThat(saveHb("TSYS0001", ""","appLockVersion":0""")[0]).isEqualTo(HeartbeatReply.UPDATE_AVAILABLE)
        assertThat(saveHb("TSYS0001", "")[0]).isEqualTo(HeartbeatReply.OK)

        val events = """},"appLockEvents":[{"time":"2026-12-03T10:15:00.000Z","type":"FAILED"},
            {"time":"2026-12-03T10:16:00.000Z","type":"LOCKOUT"},{"time":"x","type":"BOGUS"}],"x":{"""
        saveHb("TSYS0001", events)
        saveHb("TSYS0001", events) // повторение в рамките на 60 s
        val stored = jdbc.sql("SELECT type FROM app_lock_event WHERE terminal_id = $tsysId ORDER BY id").query(String::class.java).list()
        assertThat(stored).containsExactly("FAILED", "LOCKOUT")
    }
}
