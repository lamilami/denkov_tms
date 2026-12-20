package bg.datecs.tms

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.post

/** Web: мърчанти, локации, свързване на терминали, процесорни профили – права по роля и организация. */
class MerchantProfileTest : WebTestBase() {

    private fun checkVer(sn: String) = json(
        mvc.post("$API/$sn/checkVer") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_JSON
            content = withSn(fixture("checkVer.json"), sn)
        }.andReturn(),
    )

    private fun auditCount(action: String) =
        jdbc.sql("SELECT count(*) FROM audit_log WHERE action = :a").param("a", action).query(Long::class.java).single()

    // ---------- мърчанти ----------

    @Test
    fun `merchant manager creates a merchant, location and links a terminal of its organization`() {
        val (dist, distTerminal) = distributorWithTerminal()
        user("mm", "MERCHANT_MANAGER", dist)
        val s = login("mm")

        // Без организация в заявката – своята; чужда организация – отказ.
        assertThat(post(s, "/api/merchants", """{"organizationId":$orgId,"mid":"111","name":"X"}""").response.status).isEqualTo(403)
        assertThat(post(s, "/api/merchants", """{"mid":"bad mid!","name":"X"}""").response.status).isEqualTo(400)
        assertThat(post(s, "/api/merchants", """{"mid":"555000111","name":"Cafe","mcc":"58"}""").response.status).isEqualTo(400)
        // Адресът и бонът са на първата (скрита) локация, която се създава заедно с мърчанта.
        assertThat(post(s, "/api/merchants", """{"mid":"555000111","name":"Cafe","address":{"timezone":"Mars/Base"}}""").response.status).isEqualTo(400)
        val created = post(
            s, "/api/merchants",
            """{"mid":"555000111","name":"Cafe","mcc":"5814","currencyCode":"840","qsrLimit":25.5,"notes":"VIP",
                "address":{"city":"Austin","timezone":"America/Chicago","receiptLine1":"Thanks"}}""",
        )
        assertThat(created.response.status).isEqualTo(200)
        val m = json(created)
        assertThat(m["organization"]["id"].asLong()).isEqualTo(dist)
        assertThat(m["notes"].asText()).isEqualTo("VIP")
        assertThat(m["locations"].map { it["name"].asText() + "/" + it["city"].asText() }).containsExactly("Main/Austin")
        val mid = m["id"].asLong()
        val loc = m["locations"][0]["id"].asLong()
        assertThat(post(s, "/api/merchants", """{"mid":"555000111","name":"Dup"}""").response.status).isEqualTo(400)

        // Терминалът без локация е NYAS; кандидат за свързване е само терминалът на същата организация.
        assertThat(checkVer("DIST0001")["retCode"].asText()).isEqualTo("NYAS")
        assertThat(json(get(s, "/api/merchants/$mid/linkable-terminals")).map { it["sn"].asText() }).containsExactly("DIST0001")
        assertThat(post(s, "/api/locations/$loc/terminals", """{"terminalIds":[$tsysId]}""").response.status).isEqualTo(400)
        val linked = json(post(s, "/api/locations/$loc/terminals", """{"terminalIds":[$distTerminal]}"""))
        assertThat(linked["locations"][0]["terminals"].map { it["sn"].asText() }).containsExactly("DIST0001")
        assertThat(checkVer("DIST0001")["retCode"].asText()).isNotEqualTo("NYAS")
        assertThat(post(s, "/api/locations/$loc/terminals", """{"terminalIds":[$distTerminal]}""").response.status).isEqualTo(400)

        val edited = json(patch(s, "/api/merchants/$mid", """{"name":"Corner Cafe","phone":"","address":{"city":"Dallas"}}"""))
        assertThat(edited["name"].asText()).isEqualTo("Corner Cafe")
        assertThat(edited["mcc"].asText()).isEqualTo("5814")
        assertThat(edited["phone"].isNull).isTrue()
        assertThat(edited["locations"][0]["city"].asText()).isEqualTo("Dallas")
        assertThat(edited["locations"][0]["timezone"].asText()).isEqualTo("America/Chicago")
        assertThat(patch(s, "/api/merchants/$mid", """{"organizationId":$orgId}""").response.status).isEqualTo(400)
        // Със 2+ локации адресът се сменя по локации, не през мърчанта.
        assertThat(post(s, "/api/merchants/$mid/locations", """{"name":"Second","timezone":"Mars/Base"}""").response.status).isEqualTo(400)
        assertThat(json(post(s, "/api/merchants/$mid/locations", """{"name":"Second"}"""))["locations"].size()).isEqualTo(2)
        assertThat(patch(s, "/api/merchants/$mid", """{"address":{"city":"Austin"}}""").response.status).isEqualTo(400)
        assertThat(json(get(s, "/api/terminals/$distTerminal"))["merchant"]["locationCount"].asInt()).isEqualTo(2)

        val unlinked = json(delete(s, "/api/locations/$loc/terminals/$distTerminal"))
        assertThat(unlinked["locations"].sumOf { it["terminals"].size() }).isEqualTo(0)
        assertThat(checkVer("DIST0001")["retCode"].asText()).isEqualTo("NYAS")

        for (a in listOf("MERCHANT_CREATE", "MERCHANT_UPDATE", "LOCATION_UPDATE", "TERMINAL_LINK", "TERMINAL_UNLINK")) {
            assertThat(auditCount(a)).`as`(a).isEqualTo(1)
        }
        assertThat(auditCount("LOCATION_CREATE")).isEqualTo(2) // Main с мърчанта + Second
    }

    @Test
    fun `merchants are scoped by organization, viewer is read-only`() {
        val dist = distributor()
        user("mm", "MERCHANT_MANAGER", dist)
        user("v", "VIEWER", dist)
        val datecsMerchant = jdbc.sql("SELECT id FROM merchant").query(Long::class.java).single()

        val mm = login("mm")
        assertThat(json(get(mm, "/api/merchants"))["total"].asLong()).isEqualTo(0)
        assertThat(get(mm, "/api/merchants/$datecsMerchant").response.status).isEqualTo(404)
        assertThat(patch(mm, "/api/merchants/$datecsMerchant", """{"name":"Hacked"}""").response.status).isEqualTo(404)

        val v = login("v")
        assertThat(get(v, "/api/merchants").response.status).isEqualTo(200)
        assertThat(post(v, "/api/merchants", """{"mid":"1","name":"X"}""").response.status).isEqualTo(403)

        val admin = adminSession()
        val all = json(get(admin, "/api/merchants?q=diner"))
        assertThat(all["total"].asLong()).isEqualTo(1)
        assertThat(all["items"][0]["terminals"].asInt()).isEqualTo(2)
        val detail = json(get(admin, "/api/merchants/$datecsMerchant"))
        assertThat(detail["locations"][0]["terminals"].map { it["sn"].asText() }).containsExactly("FISV0001", "TSYS0001")
        // Администраторът създава в коя да е организация.
        assertThat(json(post(admin, "/api/merchants", """{"organizationId":$dist,"mid":"777","name":"Shop"}"""))["organization"]["id"].asLong()).isEqualTo(dist)
    }

    // ---------- профили ----------

    @Test
    fun `global templates are admin-only, config changes reach the terminal in checkVer`() {
        val dist = distributor()
        user("mm", "MERCHANT_MANAGER", dist)
        val mm = login("mm")
        val global = jdbc.sql("SELECT id FROM processor_profile WHERE name = 'TSYS default'").query(Long::class.java).single()

        val list = json(get(mm, "/api/profiles"))
        assertThat(list.map { it["name"].asText() }).contains("TSYS default", "Fiserv RDA075")
        assertThat(list.first { it["id"].asLong() == global }["editable"].asBoolean()).isFalse()
        assertThat(patch(mm, "/api/profiles/$global", """{"config":{"bin":"1"}}""").response.status).isEqualTo(403)
        assertThat(post(mm, "/api/profiles", """{"name":"G","processor":"TSYS","global":true}""").response.status).isEqualTo(403)

        val admin = adminSession()
        assertThat(json(get(admin, "/api/profiles/$global"))["terminals"].asInt()).isEqualTo(1)
        val updated = patch(admin, "/api/profiles/$global", """{"config":{"bin":"888888","agentBank":"000000","agentChain":"111111","storeNumber":5}}""")
        assertThat(updated.response.status).isEqualTo(200)
        val cfg = checkVer("TSYS0001")["configuration"]["processorConfig"]
        assertThat(cfg["bin"].asText()).isEqualTo("888888")
        assertThat(cfg["storeNumber"].asInt()).isEqualTo(5)
        assertThat(cfg["terminalNumber"].asText()).isEqualTo("0001") // собствената стойност на терминала остава
        assertThat(patch(admin, "/api/profiles/$global", """{"processor":"FISERV"}""").response.status).isEqualTo(400)

        val audit = jdbc.sql("SELECT old_value::text, new_value::text FROM audit_log WHERE action = 'PROFILE_UPDATE'")
            .query { rs, _ -> rs.getString(1) to rs.getString(2) }.single()
        assertThat(audit.first).contains("999991")
        assertThat(audit.second).contains("888888")
    }

    @Test
    fun `profiles reject secrets, validate Fiserv projects and can be copied`() {
        val dist = distributor()
        user("mm", "MERCHANT_MANAGER", dist)
        val mm = login("mm")

        assertThat(post(mm, "/api/profiles", """{"name":"P","processor":"TSYS","config":{"authenticationCode":"x"}}""").response.status).isEqualTo(400)
        assertThat(post(mm, "/api/profiles", """{"name":"P","processor":"FISERV","config":{"DID":"x"}}""").response.status).isEqualTo(400)
        assertThat(post(mm, "/api/profiles", """{"name":"P","processor":"FISERV"}""").response.status).isEqualTo(400)
        assertThat(post(mm, "/api/profiles", """{"name":"P","processor":"TSYS","fiservProject":"RDA075"}""").response.status).isEqualTo(400)
        assertThat(post(mm, "/api/profiles", """{"name":"P","processor":"TSYS","config":{"1bad":"x"}}""").response.status).isEqualTo(400)
        assertThat(post(mm, "/api/profiles", """{"name":"P","processor":"TSYS","config":{"nested":{"a":1}}}""").response.status).isEqualTo(400)
        assertThat(post(mm, "/api/profiles", """{"name":"tsys DEFAULT","processor":"TSYS"}""").response.status).isEqualTo(400)

        val p = json(post(mm, "/api/profiles", """{"name":"Dist Fiserv","processor":"FISERV","fiservProject":"rda068","config":{"groupId":"20002","serviceId":"160"}}"""))
        assertThat(p["organization"]["id"].asLong()).isEqualTo(dist)
        assertThat(p["fiservProject"].asText()).isEqualTo("RDA068")
        assertThat(p["editable"].asBoolean()).isTrue()

        val global = jdbc.sql("SELECT id FROM processor_profile WHERE name = 'Fiserv RDA075'").query(Long::class.java).single()
        val copy = json(post(mm, "/api/profiles/$global/copy", """{"name":"My RDA075"}"""))
        assertThat(copy["organization"]["id"].asLong()).isEqualTo(dist)
        assertThat(copy["config"]["tppId"].asText()).isEqualTo("RDA075")
        assertThat(copy["terminals"].asInt()).isEqualTo(0)

        // Друг дистрибутор не вижда профилите на първия.
        val other = distributor("Other")
        user("mm2", "MERCHANT_MANAGER", other)
        val mm2 = login("mm2")
        assertThat(json(get(mm2, "/api/profiles")).map { it["name"].asText() }).doesNotContain("Dist Fiserv", "My RDA075")
        assertThat(get(mm2, "/api/profiles/${p["id"].asLong()}").response.status).isEqualTo(404)
    }
}
