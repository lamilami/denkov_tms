package bg.datecs.tms

import bg.datecs.tms.web.Totp
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post

/** Web API: вход с TOTP, роли, организации, CSRF, терминали, временна парола. */
class WebApiTest : PosTestBase() {
    @Autowired lateinit var encoder: PasswordEncoder

    private val mapper = jacksonObjectMapper()
    private val password = "Correct-Horse-1"

    // ---------- помощни ----------

    private fun user(name: String, role: String, org: Long = orgId, totpSecret: String? = null, mustChange: Boolean = false): Long =
        jdbc.sql(
            """
            INSERT INTO app_user (organization_id, username, password_hash, role, totp_secret_encrypted, must_change_password)
            VALUES (:o, :u, :h, :r, :t, :m) RETURNING id
            """,
        ).param("o", org).param("u", name).param("h", encoder.encode(password)).param("r", role)
            .param("t", totpSecret?.let(cipher::encrypt), java.sql.Types.BINARY).param("m", mustChange)
            .query(Long::class.java).single()

    private fun post(session: MockHttpSession, path: String, body: String = "{}", withCsrf: Boolean = true): MvcResult =
        mvc.post(path) {
            this.session = session
            contentType = MediaType.APPLICATION_JSON
            content = body
            if (withCsrf) with(csrf())
        }.andReturn()

    private fun get(session: MockHttpSession, path: String): MvcResult = mvc.get(path) { this.session = session }.andReturn()

    private fun json(r: MvcResult): JsonNode = mapper.readTree(r.response.contentAsString)

    /** Вход с парола (+ TOTP, ако има тайна). */
    private fun login(name: String, totpSecret: String? = null): MockHttpSession {
        val s = MockHttpSession()
        val r = post(s, "/api/auth/login", """{"username":"$name","password":"$password"}""")
        assertThat(r.response.status).isEqualTo(200)
        if (totpSecret != null) {
            assertThat(json(r)["status"].asText()).isEqualTo("TOTP_REQUIRED")
            val t = post(s, "/api/auth/totp", """{"code":"${Totp.code(totpSecret, Totp.step())}"}""")
            assertThat(t.response.status).isEqualTo(200)
        } else {
            assertThat(json(r)["status"].asText()).isEqualTo("OK")
        }
        return s
    }

    private fun distributorWithTerminal(): Pair<Long, Long> {
        val dist = id("INSERT INTO organization (name, type) VALUES ('Dist', 'DISTRIBUTOR') RETURNING id")
        val t = id("INSERT INTO terminal (sn, organization_id, model, processor, tid) VALUES ('DIST0001', $dist, 'DX8000', 'TSYS', '00000009') RETURNING id")
        return dist to t
    }

    // ---------- вход ----------

    @Test
    fun `admin enrols TOTP at first sign-in, a used code cannot be replayed`() {
        user("boss", "ADMIN")
        val s = MockHttpSession()
        val r = json(post(s, "/api/auth/login", """{"username":"BOSS","password":"$password"}"""))
        assertThat(r["status"].asText()).isEqualTo("TOTP_SETUP")
        assertThat(r["otpauthUri"].asText()).startsWith("otpauth://totp/TMS%20BlueServ:boss?secret=")
        val secret = r["secret"].asText()

        // Без TOTP няма достъп.
        assertThat(get(s, "/api/terminals").response.status).isEqualTo(401)
        assertThat(post(s, "/api/auth/totp", """{"code":"000000"}""").response.status).isEqualTo(401)
        val code = Totp.code(secret, Totp.step())
        assertThat(post(s, "/api/auth/totp", """{"code":"$code"}""").response.status).isEqualTo(200)
        val me = json(get(s, "/api/auth/me"))
        assertThat(me["role"].asText()).isEqualTo("ADMIN")
        assertThat(me["permissions"].map { it.asText() }).contains("USERS_MANAGE", "APP_LOCK_TEMP_PASSWORD")

        // Нов вход със същия код в същия 30-секунден прозорец – отказ.
        val s2 = MockHttpSession()
        assertThat(json(post(s2, "/api/auth/login", """{"username":"boss","password":"$password"}"""))["status"].asText()).isEqualTo("TOTP_REQUIRED")
        assertThat(post(s2, "/api/auth/totp", """{"code":"$code"}""").response.status).isEqualTo(401)

        val actions = jdbc.sql("SELECT action FROM audit_log ORDER BY id").query(String::class.java).list()
        assertThat(actions).contains("TOTP_ENROLLED", "LOGIN", "LOGIN_FAILED")
    }

    @Test
    fun `five wrong passwords lock the account for 15 minutes`() {
        user("victim", "VIEWER")
        repeat(5) {
            assertThat(post(MockHttpSession(), "/api/auth/login", """{"username":"victim","password":"wrong-password"}""").response.status).isEqualTo(401)
        }
        val locked = post(MockHttpSession(), "/api/auth/login", """{"username":"victim","password":"$password"}""")
        assertThat(locked.response.status).isEqualTo(423)
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE action = 'LOGIN_LOCKED'").query(Long::class.java).single()).isEqualTo(1)
        // Непознат потребител – същото съобщение като грешна парола.
        assertThat(json(post(MockHttpSession(), "/api/auth/login", """{"username":"nobody","password":"x"}"""))["error"].asText())
            .isEqualTo("Invalid username or password")
    }

    @Test
    fun `unauthenticated is 401, missing CSRF token is 403`() {
        assertThat(get(MockHttpSession(), "/api/terminals").response.status).isEqualTo(401)
        assertThat(get(MockHttpSession(), "/api/auth/me").response.status).isEqualTo(401)
        user("v", "VIEWER")
        val noCsrf = post(MockHttpSession(), "/api/auth/login", """{"username":"v","password":"$password"}""", withCsrf = false)
        assertThat(noCsrf.response.status).isEqualTo(403)
    }

    @Test
    fun `new user must change the password before anything else`() {
        val secret = Totp.generateSecret()
        user("boss", "ADMIN", totpSecret = secret)
        val admin = login("boss", secret)
        val created = post(admin, "/api/admin/users", """{"username":"newbie","role":"VIEWER","organizationId":$orgId,"password":"Initial-Pass-1"}""")
        assertThat(created.response.status).isEqualTo(200)
        assertThat(json(created)["mustChangePassword"].asBoolean()).isTrue()
        // Администратор и Оператор на файлове – само в Datecs.
        val (dist, _) = distributorWithTerminal()
        assertThat(post(admin, "/api/admin/users", """{"username":"x1","role":"ADMIN","organizationId":$dist,"password":"Initial-Pass-1"}""").response.status).isEqualTo(400)

        val s = MockHttpSession()
        assertThat(post(s, "/api/auth/login", """{"username":"newbie","password":"Initial-Pass-1"}""").response.status).isEqualTo(200)
        assertThat(json(get(s, "/api/auth/me"))["mustChangePassword"].asBoolean()).isTrue()
        assertThat(get(s, "/api/terminals").response.status).isEqualTo(403)
        assertThat(post(s, "/api/auth/password", """{"currentPassword":"Initial-Pass-1","newPassword":"short"}""").response.status).isEqualTo(400)
        assertThat(post(s, "/api/auth/password", """{"currentPassword":"Initial-Pass-1","newPassword":"My-Own-Pass-1"}""").response.status).isEqualTo(200)
        assertThat(get(s, "/api/terminals").response.status).isEqualTo(200)
        // Админът не може да промени собствената си роля.
        val me = json(get(admin, "/api/auth/me"))["id"].asLong()
        assertThat(mvc.patch(admin, "/api/admin/users/$me", """{"role":"VIEWER"}""").response.status).isEqualTo(400)
    }

    private fun org.springframework.test.web.servlet.MockMvc.patch(s: MockHttpSession, path: String, body: String) =
        perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch(path).session(s)
                .contentType(MediaType.APPLICATION_JSON).content(body).with(csrf()),
        ).andReturn()

    // ---------- роли и организации ----------

    @Test
    fun `viewer sees only own organization, read-only, without secrets`() {
        val (dist, distTerminal) = distributorWithTerminal()
        user("dview", "VIEWER", dist)
        val s = login("dview")

        val page = json(get(s, "/api/terminals"))
        assertThat(page["total"].asLong()).isEqualTo(1)
        assertThat(page["items"][0]["sn"].asText()).isEqualTo("DIST0001")
        assertThat(get(s, "/api/terminals/$tsysId").response.status).isEqualTo(404)
        assertThat(json(get(s, "/api/terminals/$distTerminal")).has("secrets")).isTrue()
        assertThat(json(get(s, "/api/terminals/$distTerminal"))["secrets"].isNull).isTrue()
        assertThat(get(s, "/api/admin/users").response.status).isEqualTo(403)
        assertThat(post(s, "/api/terminals/$distTerminal/block", """{"reason":"x"}""").response.status).isEqualTo(403)
        assertThat(json(get(s, "/api/organizations")).map { it["name"].asText() }).containsExactly("Dist")
    }

    @Test
    fun `admin sees all terminals with filters, paging and sorting`() {
        distributorWithTerminal()
        val secret = Totp.generateSecret()
        user("boss", "ADMIN", totpSecret = secret)
        val s = login("boss", secret)
        assertThat(json(get(s, "/api/terminals"))["total"].asLong()).isEqualTo(3)
        assertThat(json(get(s, "/api/terminals?processor=FISERV"))["items"].map { it["sn"].asText() }).containsExactly("FISV0001")
        assertThat(json(get(s, "/api/terminals?q=887000003193"))["total"].asLong()).isEqualTo(2)
        val sorted = json(get(s, "/api/terminals?sort=sn,desc&size=2"))
        assertThat(sorted["items"].map { it["sn"].asText() }).containsExactly("TSYS0001", "FISV0001")
        assertThat(sorted["total"].asLong()).isEqualTo(3)
        assertThat(json(get(s, "/api/terminals?connectivity=ONLINE"))["total"].asLong()).isEqualTo(0)
    }

    // ---------- действия по терминал ----------

    @Test
    fun `support issues a temporary password once, it is audited and the terminal gets mustChange`() {
        val secret = Totp.generateSecret()
        user("sup", "SUPPORT", totpSecret = secret)
        val s = login("sup", secret)

        assertThat(post(s, "/api/terminals/$tsysId/app-lock/temporary-password", """{"reason":" "}""").response.status).isEqualTo(400)
        val r = post(s, "/api/terminals/$tsysId/app-lock/temporary-password", """{"reason":"Caller verified by MID"}""")
        assertThat(r.response.status).isEqualTo(200)
        assertThat(r.response.getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store")
        val pw = json(r)["password"].asText()
        assertThat(pw).matches("^[2-9A-HJ-NP-Z]{8}$")

        val detail = json(get(s, "/api/terminals/$tsysId"))
        assertThat(detail["appLock"]["mustChange"].asBoolean()).isTrue()
        assertThat(detail["appLock"]["updatedBy"].asText()).isEqualTo("sup")
        assertThat(detail["secrets"].map { it["last4"].asText() }).contains("1234")
        assertThat(detail.toString()).doesNotContain(pw).doesNotContain("AUTH-1234")

        val audit = jdbc.sql("SELECT reason, new_value::text FROM audit_log WHERE action = 'APP_LOCK_TEMP_PASSWORD'")
            .query { rs, _ -> rs.getString(1) to rs.getString(2) }.single()
        assertThat(audit.first).isEqualTo("Caller verified by MID")
        assertThat(audit.second).doesNotContain(pw)
    }

    @Test
    fun `distributor support cannot act on Datecs terminals`() {
        val (dist, distTerminal) = distributorWithTerminal()
        val secret = Totp.generateSecret()
        user("dsup", "SUPPORT", dist, totpSecret = secret)
        val s = login("dsup", secret)
        assertThat(post(s, "/api/terminals/$tsysId/app-lock/temporary-password", """{"reason":"x"}""").response.status).isEqualTo(404)
        assertThat(post(s, "/api/terminals/$tsysId/block", """{"reason":"x"}""").response.status).isEqualTo(404)
        assertThat(post(s, "/api/terminals/$distTerminal/app-lock/temporary-password", """{"reason":"x"}""").response.status).isEqualTo(200)
    }

    @Test
    fun `blocking from Web makes checkVer answer BLOCKED`() {
        val secret = Totp.generateSecret()
        user("sup", "SUPPORT", totpSecret = secret)
        val s = login("sup", secret)
        assertThat(post(s, "/api/terminals/$tsysId/block", """{"reason":""}""").response.status).isEqualTo(400)
        assertThat(json(post(s, "/api/terminals/$tsysId/block", """{"reason":"Stolen"}"""))["status"].asText()).isEqualTo("BLOCKED")

        val pos = mvc.post("$API/TSYS0001/checkVer") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_JSON
            content = withSn(fixture("checkVer.json"), "TSYS0001")
        }.andReturn()
        assertThat(json(pos)["retCode"].asText()).isEqualTo("BLOCKED")

        assertThat(json(post(s, "/api/terminals/$tsysId/unblock", """{"reason":"Found"}"""))["status"].asText()).isEqualTo("ACTIVE")
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE action IN ('TERMINAL_BLOCK','TERMINAL_UNBLOCK')").query(Long::class.java).single()).isEqualTo(2)
    }
}
