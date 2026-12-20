package bg.datecs.tms

import com.fasterxml.jackson.databind.JsonNode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpSession
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart

/** Файлове, кампании (ред на инсталиране, модели, пауза, повторение) и мониторинг на парка. */
class UpdatesMonitoringTest : WebTestBase() {

    // ---------- помощни ----------

    private fun uploadFile(s: MockHttpSession, app: String, version: String, models: String? = null, content: String = "$app-$version"): MvcResult =
        mvc.perform(
            multipart("/api/files").file(MockMultipartFile("file", "$app-$version.bin", "application/octet-stream", content.toByteArray()))
                .param("appIdentifier", app).param("version", version)
                .apply { if (models != null) param("models", models) }
                .session(s).with(csrf()),
        ).andReturn()

    private fun publishedFile(s: MockHttpSession, app: String, version: String, models: String? = null): Long {
        val r = uploadFile(s, app, version, models)
        assertThat(r.response.status).`as`(r.response.contentAsString).isEqualTo(200)
        val id = json(r)["id"].asLong()
        assertThat(json(post(s, "/api/files/$id/publish"))["status"].asText()).isEqualTo("PUBLISHED")
        return id
    }

    private fun campaign(s: MockHttpSession, name: String, fileId: Long, target: String = """{"all":true}""", priority: Int = 1): JsonNode {
        val r = post(s, "/api/campaigns", """{"name":"$name","fileId":$fileId,"target":$target,"priority":$priority,"start":true}""")
        assertThat(r.response.status).`as`(r.response.contentAsString).isEqualTo(200)
        return json(r)
    }

    private fun checkVer(sn: String) = json(
        mvc.post("$API/$sn/checkVer") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_JSON
            content = withSn(fixture("checkVer.json"), sn)
        }.andReturn(),
    )

    private fun saveHb(sn: String, battery: Int, charging: Boolean) {
        mvc.post("$API/saveHB") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_JSON
            content = """{"terminal":{"sn":"$sn"},"versions":{"apk":"17.0.0","firmware":"1.0.5"},"deviceState":{"battery":$battery,"charging":$charging,"commType":"LTE"}}"""
        }.andReturn()
    }

    private fun upResult(sn: String, app: String, version: String, result: String) {
        mvc.post("/sxtms/online/tms/$sn/upResult") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_FORM_URLENCODED
            param("message", """{"appIdentifier":"$app","appNewVer":"$version","result":"$result"}""")
        }.andReturn()
    }

    // ---------- файлове и кампании ----------

    @Test
    fun `file operator uploads, publishes and distributes files in install order, only to fitting models`() {
        user("fop", "FILE_OPERATOR")
        val s = login("fop")

        // Качване: неизменяема версия, проверки, права.
        val draft = json(uploadFile(s, "APK", "17.2.0", models = "DX8000"))
        assertThat(draft["status"].asText()).isEqualTo("DRAFT")
        assertThat(draft["models"].map { it.asText() }).containsExactly("DX8000")
        assertThat(draft["sha256"].asText()).hasSize(64)
        assertThat(uploadFile(s, "APK", "17.2.0").response.status).isEqualTo(400)
        assertThat(uploadFile(s, "APK", "bad version!").response.status).isEqualTo(400)
        assertThat(uploadFile(s, "XYZ", "1.0").response.status).isEqualTo(400)
        user("v", "VIEWER")
        assertThat(uploadFile(login("v"), "APK", "9.9.9").response.status).isEqualTo(403)
        val apk = draft["id"].asLong()
        assertThat(post(s, "/api/campaigns", """{"name":"x","fileId":$apk,"target":{"all":true}}""").response.status).isEqualTo(400) // чернова
        assertThat(json(post(s, "/api/files/$apk/publish"))["status"].asText()).isEqualTo("PUBLISHED")

        // Преглед и кампания с ред на инсталиране 2.
        val preview = json(post(s, "/api/campaigns/preview", """{"fileId":$apk,"target":{"sns":["TSYS0001","fisv0001"]}}"""))
        assertThat(preview["targeted"].asInt()).isEqualTo(2)
        assertThat(post(s, "/api/campaigns", """{"name":"x","fileId":$apk,"target":{}}""").response.status).isEqualTo(400)
        val c = campaign(s, "APK 17.2.0", apk, priority = 2)
        assertThat(c["status"].asText()).isEqualTo("ACTIVE")
        assertThat(c["targetSummary"].asText()).isEqualTo("All terminals")
        assertThat(c["counts"]["targeted"].asInt()).isEqualTo(2)
        assertThat(c["counts"]["waiting"].asInt()).isEqualTo(2)

        // Фърмуер само за DX9000 – не стига до DX8000.
        val fr = publishedFile(s, "FR", "1.0.9", models = "DX9000")
        assertThat(json(post(s, "/api/campaigns/preview", """{"fileId":$fr,"target":{"all":true}}"""))["incompatible"].asInt()).isEqualTo(2)
        campaign(s, "FR 1.0.9", fr)
        // PIN pad с ред 1 – инсталира се преди APK.
        val pinpad = publishedFile(s, "PINPAD", "2.0")
        campaign(s, "PINPAD 2.0", pinpad, priority = 1)

        val offers = checkVer("TSYS0001")["appInfos"]
        assertThat(offers.map { it["appIdentifier"].asText() + ":" + it["priority"].asText() }).containsExactly("PINPAD:1", "APK:2")
        assertThat(offers[1]["appUpFlag"].asText()).isEqualTo("Y")
        val detail = json(get(s, "/api/campaigns/${c["id"].asLong()}"))
        assertThat(detail["counts"]["offered"].asInt()).isEqualTo(1)
        assertThat(detail["counts"]["waiting"].asInt()).isEqualTo(1)

        // Грешка → „повтори неуспешните“ създава нова кампания само за тях.
        upResult("TSYS0001", "APK", "17.2.0", "FAIL")
        assertThat(json(get(s, "/api/campaigns/${c["id"].asLong()}"))["counts"]["failed"].asInt()).isEqualTo(1)
        assertThat(checkVer("TSYS0001")["appInfos"].map { it["appIdentifier"].asText() }).containsExactly("PINPAD")
        val retry = json(post(s, "/api/campaigns/${c["id"].asLong()}/retry-failed"))
        assertThat(retry["name"].asText()).isEqualTo("APK 17.2.0 – retry 1")
        assertThat(retry["target"]["sns"].map { it.asText() }).containsExactly("TSYS0001")
        assertThat(checkVer("TSYS0001")["appInfos"].map { it["appIdentifier"].asText() }).contains("APK")
        val failedList = json(get(s, "/api/campaigns/${c["id"].asLong()}/terminals?state=FAIL"))
        assertThat(failedList.map { it["sn"].asText() }).containsExactly("TSYS0001")

        // Пауза, отказ, архив.
        val retryId = retry["id"].asLong()
        assertThat(json(post(s, "/api/campaigns/$retryId/action", """{"action":"PAUSE"}"""))["status"].asText()).isEqualTo("PAUSED")
        assertThat(checkVer("TSYS0001")["appInfos"].map { it["appIdentifier"].asText() }).doesNotContain("APK")
        assertThat(post(s, "/api/campaigns/$retryId/action", """{"action":"START"}""").response.status).isEqualTo(400)
        assertThat(post(s, "/api/files/$apk/archive").response.status).isEqualTo(400) // кампании го ползват
        post(s, "/api/campaigns/$retryId/action", """{"action":"CANCEL"}""")
        post(s, "/api/campaigns/${c["id"].asLong()}/action", """{"action":"COMPLETE"}""")
        assertThat(json(post(s, "/api/files/$apk/archive"))["status"].asText()).isEqualTo("ARCHIVED")

        val audit = jdbc.sql("SELECT DISTINCT action FROM audit_log WHERE entity_type IN ('FILE', 'CAMPAIGN')").query(String::class.java).list()
        assertThat(audit).contains("FILE_UPLOAD", "FILE_PUBLISH", "FILE_ARCHIVE", "CAMPAIGN_CREATE", "CAMPAIGN_PAUSE", "CAMPAIGN_CANCEL", "CAMPAIGN_COMPLETE")
    }

    // ---------- мониторинг ----------

    @Test
    fun `dashboard counts and fleet heartbeat list with filters and CSV export`() {
        checkVer("TSYS0001")
        saveHb("TSYS0001", battery = 12, charging = false)
        val admin = adminSession()

        val sum = json(get(admin, "/api/monitoring/summary"))
        assertThat(sum["total"].asInt()).isEqualTo(2)
        assertThat(sum["byStatus"]["ACTIVE"].asInt()).isEqualTo(2)
        assertThat(sum["online"].asInt()).isEqualTo(1)
        assertThat(sum["neverSeen"].asInt()).isEqualTo(1)
        assertThat(sum["lowBattery"].asInt()).isEqualTo(1)
        assertThat(sum["apkVersions"].map { it["label"].asText() + "=" + it["count"].asInt() }).contains("17.0.0=1", "unknown=1")

        val all = json(get(admin, "/api/monitoring/heartbeats"))
        assertThat(all["total"].asInt()).isEqualTo(2)
        val online = json(get(admin, "/api/monitoring/heartbeats?connectivity=ONLINE"))["items"]
        assertThat(online.map { it["sn"].asText() }).containsExactly("TSYS0001")
        assertThat(online[0]["battery"].asInt()).isEqualTo(12)
        assertThat(online[0]["commType"].asText()).isEqualTo("LTE")
        assertThat(json(get(admin, "/api/monitoring/heartbeats?connectivity=NEVER"))["items"].map { it["sn"].asText() }).containsExactly("FISV0001")
        assertThat(json(get(admin, "/api/monitoring/heartbeats?lowBattery=true"))["total"].asInt()).isEqualTo(1)
        assertThat(json(get(admin, "/api/monitoring/heartbeats?staleDays=1"))["items"].map { it["sn"].asText() }).containsExactly("FISV0001")

        val csv = get(admin, "/api/monitoring/heartbeats/export?connectivity=ONLINE").response
        assertThat(csv.contentType).startsWith("text/csv")
        assertThat(csv.contentAsString).contains("serial_number,tid").contains("TSYS0001,00000001")

        // Дистрибуторът вижда само своите терминали.
        val dist = distributor()
        user("dv", "VIEWER", dist)
        val d = login("dv")
        assertThat(json(get(d, "/api/monitoring/summary"))["total"].asInt()).isEqualTo(0)
        assertThat(json(get(d, "/api/monitoring/heartbeats"))["total"].asInt()).isEqualTo(0)
    }
}
