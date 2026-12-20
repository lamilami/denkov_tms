package bg.datecs.tms

import bg.datecs.tms.update.PackageStorage
import bg.datecs.tms.web.Totp
import com.fasterxml.jackson.databind.JsonNode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import java.nio.file.Files

/** Web: нов терминал в склада, редакция, тайни, жизнен цикъл, подмяна на устройство, среда. */
class TerminalAdminTest : WebTestBase() {
    @Autowired lateinit var storage: PackageStorage

    // ---------- помощни ----------

    private fun checkVer(sn: String): JsonNode = json(
        mvc.post("$API/$sn/checkVer") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_JSON
            content = withSn(fixture("checkVer.json"), sn)
        }.andReturn(),
    )

    private fun put(s: MockHttpSession, path: String, body: String) = mvc.perform(
        MockMvcRequestBuilders.put(path).session(s).contentType(MediaType.APPLICATION_JSON).content(body).with(csrf()),
    ).andReturn()

    private fun lifecycle(s: MockHttpSession, id: Long, action: String, reason: String = "test") =
        post(s, "/api/terminals/$id/lifecycle", """{"action":"$action","reason":"$reason"}""")

    private fun stockTerminal(sn: String, org: Long = orgId): Long =
        id("INSERT INTO terminal (sn, organization_id, model, status) VALUES ('$sn', $org, 'DX8000', 'IN_STOCK') RETURNING id")

    private fun appLock(terminalId: Long, version: Int) {
        jdbc.sql(
            "INSERT INTO app_lock (terminal_id, hash, salt, iterations, version) VALUES (:t, :h, :s, 100000, :v)",
        ).param("t", terminalId).param("h", "ab".repeat(32)).param("s", "cd".repeat(16)).param("v", version).update()
    }

    private fun supportSession(name: String = "sup", org: Long = orgId): MockHttpSession {
        val secret = Totp.generateSecret()
        user(name, "SUPPORT", org, totpSecret = secret)
        return login(name, secret)
    }

    private fun location(): Long = jdbc.sql("SELECT id FROM location").query(Long::class.java).single()

    // ---------- нов терминал и редакция ----------

    @Test
    fun `merchant manager adds a terminal to stock, configures it and links it to a merchant`() {
        val dist = distributor()
        user("mm", "MERCHANT_MANAGER", dist)
        val s = login("mm")
        val merchant = json(post(s, "/api/merchants", """{"mid":"555000222","name":"Cafe"}"""))
        val loc = json(post(s, "/api/merchants/${merchant["id"].asLong()}/locations", """{"name":"Main"}"""))["locations"][0]["id"].asLong()

        assertThat(post(s, "/api/terminals", """{"sn":"x"}""").response.status).isEqualTo(400)
        val created = post(s, "/api/terminals", """{"sn":"NEW00001","model":"DX8000","purchaseOrder":"PO-77"}""")
        assertThat(created.response.status).isEqualTo(200)
        val t = json(created)
        val id = t["id"].asLong()
        assertThat(t["status"].asText()).isEqualTo("IN_STOCK")
        assertThat(t["organization"]["id"].asLong()).isEqualTo(dist)
        assertThat(t["environment"].asText()).isEqualTo("PRODUCTION")
        assertThat(t["purchaseOrder"].asText()).isEqualTo("PO-77")
        assertThat(post(s, "/api/terminals", """{"sn":"new00001"}""").response.status).isEqualTo(400) // същият SN
        assertThat(checkVer("NEW00001")["retCode"].asText()).isEqualTo("NYAS")

        // Профил от друга организация, тайна в полетата, грешен процесор – отказ.
        val datecsProfile = id("INSERT INTO processor_profile (organization_id, processor, name) VALUES ($orgId, 'TSYS', 'Datecs only') RETURNING id")
        assertThat(patch(s, "/api/terminals/$id", """{"processorProfileId":$datecsProfile}""").response.status).isEqualTo(400)
        assertThat(patch(s, "/api/terminals/$id", """{"processorConfig":{"factor1":"x"}}""").response.status).isEqualTo(400)
        val fiservProfile = jdbc.sql("SELECT id FROM processor_profile WHERE name = 'Fiserv RDA075'").query(Long::class.java).single()
        assertThat(patch(s, "/api/terminals/$id", """{"processor":"TSYS","processorProfileId":$fiservProfile}""").response.status).isEqualTo(400)

        val global = jdbc.sql("SELECT id FROM processor_profile WHERE name = 'TSYS default'").query(Long::class.java).single()
        val edited = json(
            patch(s, "/api/terminals/$id", """{"tid":"00000077","processorProfileId":$global,"processorConfig":{"terminalNumber":"0077"},"heartbeatIntervalMin":30}"""),
        )
        assertThat(edited["processor"].asText()).isEqualTo("TSYS") // от профила
        assertThat(edited["tid"].asText()).isEqualTo("00000077")
        assertThat(edited["heartbeatIntervalMin"].asInt()).isEqualTo(30)

        // Тайна: само запис, после се виждат последните 4 знака.
        assertThat(put(s, "/api/terminals/$id/secrets/NOPE", """{"value":"x"}""").response.status).isEqualTo(400)
        val withSecret = json(put(s, "/api/terminals/$id/secrets/TSYS_AUTH_CODE", """{"value":"SECRET-9876"}"""))
        assertThat(withSecret["secrets"].map { it["kind"].asText() to it["last4"].asText() }).containsExactly("TSYS_AUTH_CODE" to "9876")
        assertThat(withSecret.toString()).doesNotContain("SECRET-9876")
        val audit = jdbc.sql("SELECT new_value::text FROM audit_log WHERE action = 'TERMINAL_SECRET_SET'").query(String::class.java).single()
        assertThat(audit).contains("TSYS_AUTH_CODE").doesNotContain("9876")

        // Свързване към мърчант: от склада става активен и получава всичко в checkVer.
        val linked = json(post(s, "/api/locations/$loc/terminals", """{"terminalIds":[$id]}"""))
        assertThat(linked["locations"][0]["terminals"][0]["status"].asText()).isEqualTo("ACTIVE")
        val cv = checkVer("NEW00001")
        assertThat(cv["retCode"].asText()).isEqualTo("SUCC")
        val cfg = cv["configuration"]["processorConfig"]
        assertThat(cfg["authenticationCode"].asText()).isEqualTo("SECRET-9876")
        assertThat(cfg["terminalNumber"].asText()).isEqualTo("0077")
        assertThat(cfg["bin"].asText()).isEqualTo("999991")
        assertThat(cv["configuration"]["merchant"]["mid"].asText()).isEqualTo("555000222")

        // Наблюдател и Поддръжка не редактират и не записват тайни.
        user("v", "VIEWER", dist)
        assertThat(patch(login("v"), "/api/terminals/$id", """{"model":"X"}""").response.status).isEqualTo(403)
        assertThat(put(supportSession("dsup", dist), "/api/terminals/$id/secrets/TSYS_FACTOR1", """{"value":"F1"}""").response.status).isEqualTo(403)
    }

    @Test
    fun `TID is unique within a merchant`() {
        val admin = adminSession()
        assertThat(patch(admin, "/api/terminals/$fiservId", """{"tid":"00000001"}""").response.status).isEqualTo(400)
        val spare = stockTerminal("SPARE001")
        patch(admin, "/api/terminals/$spare", """{"tid":"00000002"}""")
        assertThat(post(admin, "/api/locations/${location()}/terminals", """{"terminalIds":[$spare]}""").response.status).isEqualTo(400)
    }

    // ---------- жизнен цикъл ----------

    @Test
    fun `lifecycle transitions are explicit and return to stock clears the merchant data`() {
        val admin = adminSession()
        appLock(tsysId, 2)
        assertThat(lifecycle(admin, tsysId, "SEND_TO_REPAIR").response.status).isEqualTo(400)
        assertThat(lifecycle(admin, tsysId, "RETIRE").response.status).isEqualTo(400)
        assertThat(lifecycle(admin, tsysId, "RETURN_TO_STOCK", reason = " ").response.status).isEqualTo(400)

        val back = json(lifecycle(admin, tsysId, "RETURN_TO_STOCK", "Merchant closed"))
        assertThat(back["status"].asText()).isEqualTo("IN_STOCK")
        assertThat(back["tid"].isNull).isTrue()
        assertThat(back["locationId"].isNull).isTrue()
        assertThat(back["merchant"].isNull).isTrue()
        assertThat(back["secrets"].size()).isEqualTo(0)
        assertThat(back["processorConfig"].size()).isEqualTo(0)
        assertThat(back["appLock"]["passwordSet"].asBoolean()).isFalse()
        assertThat(checkVer("TSYS0001")["retCode"].asText()).isEqualTo("NYAS")
        assertThat(post(admin, "/api/terminals/$tsysId/block", """{"reason":"x"}""").response.status).isEqualTo(400)

        assertThat(json(lifecycle(admin, tsysId, "SEND_TO_REPAIR"))["status"].asText()).isEqualTo("IN_REPAIR")
        assertThat(checkVer("TSYS0001")["retCode"].asText()).isEqualTo("NYAS")
        assertThat(json(lifecycle(admin, tsysId, "REPAIRED"))["status"].asText()).isEqualTo("IN_STOCK")
        assertThat(json(lifecycle(admin, tsysId, "MARK_DAMAGED"))["status"].asText()).isEqualTo("DAMAGED")
        assertThat(checkVer("TSYS0001")["retCode"].asText()).isEqualTo("INVT")
        assertThat(json(lifecycle(admin, tsysId, "RESTORE"))["status"].asText()).isEqualTo("IN_STOCK")
        assertThat(json(lifecycle(admin, tsysId, "RETIRE", "End of life"))["status"].asText()).isEqualTo("RETIRED")
        assertThat(patch(admin, "/api/terminals/$tsysId", """{"model":"X"}""").response.status).isEqualTo(400)
        assertThat(lifecycle(admin, tsysId, "RESTORE").response.status).isEqualTo(400)

        val history = json(get(admin, "/api/terminals/$tsysId/history"))
        assertThat(history.map { it["action"].asText() }).containsSubsequence(
            "TERMINAL_RETIRE", "TERMINAL_RESTORE", "TERMINAL_MARK_DAMAGED", "TERMINAL_REPAIRED", "TERMINAL_SEND_TO_REPAIR", "TERMINAL_RETURN_TO_STOCK",
        )
        assertThat(history.first { it["action"].asText() == "TERMINAL_RETURN_TO_STOCK" }["reason"].asText()).isEqualTo("Merchant closed")
    }

    // ---------- подмяна на устройство ----------

    @Test
    fun `support replaces a broken device keeping TID, merchant, secrets and App Lock`() {
        val sup = supportSession()
        val spare = stockTerminal("SPARE001")
        appLock(tsysId, 3)

        assertThat(json(get(sup, "/api/terminals/$tsysId/swap-candidates")).map { it["sn"].asText() }).containsExactly("SPARE001")
        assertThat(post(sup, "/api/terminals/$tsysId/swap", """{"replacementId":$spare,"reason":""}""").response.status).isEqualTo(400)
        assertThat(post(sup, "/api/terminals/$tsysId/swap", """{"replacementId":$fiservId,"reason":"x"}""").response.status).isEqualTo(400)

        val r = post(sup, "/api/terminals/$tsysId/swap", """{"replacementId":$spare,"oldDeviceStatus":"IN_REPAIR","reason":"Screen broken","requestRkl":true}""")
        assertThat(r.response.status).isEqualTo(200)
        val n = json(r)
        assertThat(n["sn"].asText()).isEqualTo("SPARE001")
        assertThat(n["status"].asText()).isEqualTo("ACTIVE")
        assertThat(n["tid"].asText()).isEqualTo("00000001")
        assertThat(n["merchant"]["mid"].asText()).isEqualTo("887000003193")
        assertThat(n["secrets"].map { it["last4"].asText() }).containsExactly("1234")
        assertThat(n["appLock"]["version"].asInt()).isEqualTo(3)
        assertThat(n["rkl"].size()).isEqualTo(1)

        val old = json(get(sup, "/api/terminals/$tsysId"))
        assertThat(old["status"].asText()).isEqualTo("IN_REPAIR")
        assertThat(old["tid"].isNull).isTrue()
        assertThat(old["merchant"].isNull).isTrue()
        assertThat(old["secrets"].size()).isEqualTo(0)

        val cv = checkVer("SPARE001")
        assertThat(cv["retCode"].asText()).isEqualTo("SUCC")
        assertThat(cv["configuration"]["processorConfig"]["authenticationCode"].asText()).isEqualTo("AUTH-1234")
        assertThat(cv["configuration"]["processorConfig"]["terminalNumber"].asText()).isEqualTo("0001")
        assertThat(cv["xparams"]["autoRkl"].asBoolean()).isTrue()
        assertThat(cv["appLock"]["version"].asInt()).isEqualTo(3)
        assertThat(checkVer("TSYS0001")["retCode"].asText()).isEqualTo("NYAS")

        val audit = jdbc.sql("SELECT entity_id, reason FROM audit_log WHERE action = 'TERMINAL_SWAP' ORDER BY entity_id")
            .query { rs, _ -> rs.getString(1) to rs.getString(2) }.list()
        assertThat(audit).containsExactlyInAnyOrder(tsysId.toString() to "Screen broken", spare.toString() to "Screen broken")
        assertThat(post(sup, "/api/terminals/$tsysId/swap", """{"replacementId":$spare,"reason":"again"}""").response.status).isEqualTo(400)
    }

    @Test
    fun `swap and moves respect organizations`() {
        val (dist, distTerminal) = distributorWithTerminal()
        stockTerminal("SPARE001")
        val dsup = supportSession("dsup", dist)
        assertThat(get(dsup, "/api/terminals/$tsysId/swap-candidates").response.status).isEqualTo(404)
        assertThat(post(dsup, "/api/terminals/$tsysId/swap", """{"replacementId":1,"reason":"x"}""").response.status).isEqualTo(404)

        // Само Администратор мести терминал от склада към дистрибутор; активен терминал не се мести.
        val stock = stockTerminal("SHIP0001")
        user("mm", "MERCHANT_MANAGER", dist)
        assertThat(patch(login("mm"), "/api/terminals/$stock", """{"organizationId":$dist}""").response.status).isEqualTo(404)
        val admin = adminSession()
        assertThat(json(patch(admin, "/api/terminals/$stock", """{"organizationId":$dist}"""))["organization"]["id"].asLong()).isEqualTo(dist)
        assertThat(patch(admin, "/api/terminals/$tsysId", """{"organizationId":$dist}""").response.status).isEqualTo(400)
        assertThat(distTerminal).isPositive()
    }

    // ---------- среда ----------

    @Test
    fun `development files are offered only to development terminals`() {
        val f = Files.createTempFile("apk", ".apk")
        Files.write(f, "dev build".toByteArray())
        val fileId = storage.register(f, "APK", "18.0.0", null, publish = true)
        jdbc.sql("UPDATE package_file SET environment = 'DEVELOPMENT' WHERE id = $fileId").update()
        jdbc.sql("INSERT INTO campaign (name, package_file_id, target, status) VALUES ('dev', $fileId, '{\"sns\":[\"TSYS0001\"]}', 'ACTIVE')").update()

        assertThat(checkVer("TSYS0001")["appInfos"].size()).isEqualTo(0)
        val admin = adminSession()
        assertThat(json(patch(admin, "/api/terminals/$tsysId", """{"environment":"DEVELOPMENT"}"""))["environment"].asText()).isEqualTo("DEVELOPMENT")
        assertThat(checkVer("TSYS0001")["appInfos"].map { it["appNewVer"].asText() }).containsExactly("18.0.0")
        assertThat(json(get(admin, "/api/terminals?environment=DEVELOPMENT"))["items"].map { it["sn"].asText() }).containsExactly("TSYS0001")
    }
}
