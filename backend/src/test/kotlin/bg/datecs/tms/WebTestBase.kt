package bg.datecs.tms

import bg.datecs.tms.web.Totp
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders

/** Общо за тестовете на Web API: потребители, вход (с TOTP), заявки със сесия и CSRF. */
abstract class WebTestBase : PosTestBase() {
    @Autowired lateinit var encoder: PasswordEncoder

    val mapper = jacksonObjectMapper()
    val password = "Correct-Horse-1"

    fun user(name: String, role: String, org: Long = orgId, totpSecret: String? = null, mustChange: Boolean = false): Long =
        jdbc.sql(
            """
            INSERT INTO app_user (organization_id, username, password_hash, role, totp_secret_encrypted, must_change_password)
            VALUES (:o, :u, :h, :r, :t, :m) RETURNING id
            """,
        ).param("o", org).param("u", name).param("h", encoder.encode(password)).param("r", role)
            .param("t", totpSecret?.let(cipher::encrypt), java.sql.Types.BINARY).param("m", mustChange)
            .query(Long::class.java).single()

    fun post(session: MockHttpSession, path: String, body: String = "{}", withCsrf: Boolean = true): MvcResult =
        mvc.post(path) {
            this.session = session
            contentType = MediaType.APPLICATION_JSON
            content = body
            if (withCsrf) with(csrf())
        }.andReturn()

    fun get(session: MockHttpSession, path: String): MvcResult = mvc.get(path) { this.session = session }.andReturn()

    fun patch(session: MockHttpSession, path: String, body: String): MvcResult = mvc.perform(
        MockMvcRequestBuilders.patch(path).session(session).contentType(MediaType.APPLICATION_JSON).content(body).with(csrf()),
    ).andReturn()

    fun delete(session: MockHttpSession, path: String): MvcResult =
        mvc.perform(MockMvcRequestBuilders.delete(path).session(session).with(csrf())).andReturn()

    fun json(r: MvcResult): JsonNode = mapper.readTree(r.response.contentAsString)

    /** Вход с парола (+ TOTP, ако има тайна). */
    fun login(name: String, totpSecret: String? = null): MockHttpSession {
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

    /** Администратор с TOTP, вече влязъл. */
    fun adminSession(name: String = "boss"): MockHttpSession {
        val secret = Totp.generateSecret()
        user(name, "ADMIN", totpSecret = secret)
        return login(name, secret)
    }

    fun distributor(name: String = "Dist"): Long = id("INSERT INTO organization (name, type) VALUES ('$name', 'DISTRIBUTOR') RETURNING id")

    fun distributorWithTerminal(): Pair<Long, Long> {
        val dist = distributor()
        val t = id("INSERT INTO terminal (sn, organization_id, model, processor, tid) VALUES ('DIST0001', $dist, 'DX8000', 'TSYS', '00000009') RETURNING id")
        return dist to t
    }
}
