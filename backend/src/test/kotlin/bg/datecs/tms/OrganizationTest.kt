package bg.datecs.tms

import bg.datecs.tms.web.Totp
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpSession

/** Администрация на организациите: нова, редакция, спиране (потребителите ѝ не могат да влизат). */
class OrganizationTest : WebTestBase() {

    @Test
    fun `admin creates and edits organizations, a disabled organization cannot sign in`() {
        val admin = adminSession()
        assertThat(post(admin, "/api/admin/organizations", """{"name":"x"}""").response.status).isEqualTo(400)
        assertThat(post(admin, "/api/admin/organizations", """{"name":"Bad mail","contactEmail":"nope"}""").response.status).isEqualTo(400)
        val created = json(
            post(admin, "/api/admin/organizations", """{"name":"West Coast ISO","contactName":"Ann Lee","contactEmail":"ann@example.test","contactPhone":"555-0101"}"""),
        )
        assertThat(created["type"].asText()).isEqualTo("DISTRIBUTOR")
        assertThat(created["enabled"].asBoolean()).isTrue()
        val id = created["id"].asLong()
        assertThat(post(admin, "/api/admin/organizations", """{"name":"west coast iso"}""").response.status).isEqualTo(400)

        user("west", "VIEWER", id)
        val w = login("west")
        assertThat(get(w, "/api/terminals").response.status).isEqualTo(200)
        val list = json(get(admin, "/api/admin/organizations"))
        assertThat(list.first { it["id"].asLong() == id }["users"].asInt()).isEqualTo(1)

        // Спиране: отворената сесия спира веднага, нов вход не е възможен.
        val disabled = json(patch(admin, "/api/admin/organizations/$id", """{"enabled":false,"notes":"Contract ended"}"""))
        assertThat(disabled["enabled"].asBoolean()).isFalse()
        assertThat(disabled["contactName"].asText()).isEqualTo("Ann Lee")
        assertThat(get(w, "/api/terminals").response.status).isEqualTo(401)
        assertThat(post(MockHttpSession(), "/api/auth/login", """{"username":"west","password":"$password"}""").response.status).isEqualTo(401)
        assertThat(json(patch(admin, "/api/admin/organizations/$id", """{"enabled":true}"""))["enabled"].asBoolean()).isTrue()
        assertThat(post(MockHttpSession(), "/api/auth/login", """{"username":"west","password":"$password"}""").response.status).isEqualTo(200)

        // Datecs не се спира; само Администраторът управлява организациите.
        assertThat(patch(admin, "/api/admin/organizations/$orgId", """{"enabled":false}""").response.status).isEqualTo(400)
        val secret = Totp.generateSecret()
        user("sup", "SUPPORT", totpSecret = secret)
        assertThat(get(login("sup", secret), "/api/admin/organizations").response.status).isEqualTo(403)

        val actions = jdbc.sql("SELECT action FROM audit_log WHERE entity_type = 'ORGANIZATION' ORDER BY id").query(String::class.java).list()
        assertThat(actions).containsExactly("ORGANIZATION_CREATE", "ORGANIZATION_UPDATE", "ORGANIZATION_UPDATE")
    }
}
