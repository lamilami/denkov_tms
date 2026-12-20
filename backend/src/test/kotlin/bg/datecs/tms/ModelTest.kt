package bg.datecs.tms

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpSession
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart

/** Каталог с модели: само администратор; терминали, файлове и кампании – само с модели от каталога; преименуване, деактивиране, изтриване. */
class ModelTest : WebTestBase() {

    private fun upload(s: MockHttpSession, app: String, version: String, models: String): MvcResult = mvc.perform(
        multipart("/api/files").file(MockMultipartFile("file", "$app-$version.bin", "application/octet-stream", "$app-$version".toByteArray()))
            .param("appIdentifier", app).param("version", version).param("models", models).session(s).with(csrf()),
    ).andReturn()

    private fun publishedFile(s: MockHttpSession, app: String, version: String, models: String): Long {
        val r = upload(s, app, version, models)
        assertThat(r.response.status).`as`(r.response.contentAsString).isEqualTo(200)
        val id = json(r)["id"].asLong()
        assertThat(post(s, "/api/files/$id/publish").response.status).isEqualTo(200)
        return id
    }

    private fun modelId(name: String) = jdbc.sql("SELECT id FROM terminal_model WHERE name = :n").param("n", name).query(Long::class.java).single()

    private fun terminalModel(sn: String) = jdbc.sql("SELECT model FROM terminal WHERE sn = :sn").param("sn", sn).query(String::class.java).single()

    @Test
    fun `only an administrator manages models, every user sees the list`() {
        val admin = adminSession()
        user("mm", "MERCHANT_MANAGER", distributor())
        val mm = login("mm")

        assertThat(post(mm, "/api/admin/models", """{"name":"DX7000"}""").response.status).isEqualTo(403)
        assertThat(post(admin, "/api/admin/models", """{"name":" "}""").response.status).isEqualTo(400)
        assertThat(post(admin, "/api/admin/models", """{"name":"DX7000","deviceType":"TOASTER"}""").response.status).isEqualTo(400)
        val created = post(admin, "/api/admin/models", """{"name":"DX7000","manufacturer":"Datecs","deviceType":"non_android","description":"Test"}""")
        assertThat(created.response.status).`as`(created.response.contentAsString).isEqualTo(200)
        assertThat(json(created)["deviceType"].asText()).isEqualTo("NON_ANDROID")
        assertThat(post(admin, "/api/admin/models", """{"name":"dx7000"}""").response.status).isEqualTo(400) // вече има
        assertThat(patch(mm, "/api/admin/models/${modelId("DX7000")}", """{"enabled":false}""").response.status).isEqualTo(403)
        assertThat(delete(mm, "/api/admin/models/${modelId("DX7000")}").response.status).isEqualTo(403)

        val list = json(get(mm, "/api/models"))
        assertThat(list.map { it["name"].asText() }).containsExactly("DX7000", "DX8000", "DX9000")
        assertThat(list.first { it["name"].asText() == "DX8000" }["terminals"].asInt()).isEqualTo(2)
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE action = 'MODEL_CREATE'").query(Long::class.java).single()).isEqualTo(1)
    }

    @Test
    fun `terminals, files and campaigns take only catalog models, in the catalog spelling`() {
        val admin = adminSession()

        assertThat(post(admin, "/api/terminals", """{"sn":"NEW00001","model":"ZZ100"}""").response.status).isEqualTo(400)
        val t = json(post(admin, "/api/terminals", """{"sn":"NEW00001","model":"dx9000"}"""))
        assertThat(t["model"].asText()).isEqualTo("DX9000")
        assertThat(patch(admin, "/api/terminals/${t["id"].asLong()}", """{"model":"ZZ100"}""").response.status).isEqualTo(400)

        assertThat(upload(admin, "FR", "1.0.9", "DX9000, ZZ100").response.status).isEqualTo(400)
        val fileId = publishedFile(admin, "FR", "1.0.9", "dx9000; DX9000")
        assertThat(json(get(admin, "/api/files/$fileId"))["models"].map { it.asText() }).containsExactly("DX9000")

        val bad = post(admin, "/api/campaigns", """{"name":"FR","fileId":$fileId,"target":{"models":["ZZ100"]}}""")
        assertThat(bad.response.status).isEqualTo(400)
        val c = post(admin, "/api/campaigns", """{"name":"FR","fileId":$fileId,"target":{"models":["dx9000"]}}""")
        assertThat(c.response.status).`as`(c.response.contentAsString).isEqualTo(200)
        assertThat(json(c)["target"]["models"].map { it.asText() }).containsExactly("DX9000")

        val page = json(get(admin, "/api/terminals?model=dx8000"))
        assertThat(page["items"].map { it["sn"].asText() }).containsExactlyInAnyOrder("TSYS0001", "FISV0001")
    }

    @Test
    fun `an inactive model stays on its terminals but cannot be chosen again`() {
        val admin = adminSession()
        val off = json(patch(admin, "/api/admin/models/${modelId("DX8000")}", """{"enabled":false}"""))
        assertThat(off["enabled"].asBoolean()).isFalse()
        assertThat(json(get(admin, "/api/models")).map { it["name"].asText() }).containsExactly("DX9000", "DX8000") // неактивните – най-отдолу

        assertThat(post(admin, "/api/terminals", """{"sn":"NEW00002","model":"DX8000"}""").response.status).isEqualTo(400)
        val edited = patch(admin, "/api/terminals/$tsysId", """{"model":"dx8000","notes":"Counter 2"}""")
        assertThat(edited.response.status).`as`(edited.response.contentAsString).isEqualTo(200)
        assertThat(terminalModel("TSYS0001")).isEqualTo("DX8000")

        assertThat(patch(admin, "/api/terminals/$tsysId", """{"model":"DX9000"}""").response.status).isEqualTo(200)
        assertThat(patch(admin, "/api/terminals/$tsysId", """{"model":"DX8000"}""").response.status).isEqualTo(400)
        // Стар фърмуер за старите устройства все още може да се качи.
        assertThat(upload(admin, "FR", "1.0.1", "DX8000").response.status).isEqualTo(200)
    }

    @Test
    fun `renaming a model renames it on terminals, files and campaigns`() {
        val admin = adminSession()
        val fileId = publishedFile(admin, "APK", "17.3.0", "DX8000")
        val c = post(admin, "/api/campaigns", """{"name":"APK","fileId":$fileId,"target":{"models":["DX8000"]},"start":true}""")
        assertThat(c.response.status).`as`(c.response.contentAsString).isEqualTo(200)
        val campaignId = json(c)["id"].asLong()
        val dx8000 = modelId("DX8000")

        assertThat(patch(admin, "/api/admin/models/$dx8000", """{"name":"dx9000"}""").response.status).isEqualTo(400) // заето
        assertThat(patch(admin, "/api/admin/models/$dx8000", """{"name":"DX8000/2"}""").response.status).isEqualTo(400)
        val renamed = patch(admin, "/api/admin/models/$dx8000", """{"name":"DX8000 Pro"}""")
        assertThat(renamed.response.status).`as`(renamed.response.contentAsString).isEqualTo(200)

        assertThat(terminalModel("TSYS0001")).isEqualTo("DX8000 Pro")
        assertThat(terminalModel("FISV0001")).isEqualTo("DX8000 Pro")
        assertThat(json(get(admin, "/api/files/$fileId"))["models"].map { it.asText() }).containsExactly("DX8000 Pro")
        val campaign = json(get(admin, "/api/campaigns/$campaignId"))
        assertThat(campaign["target"]["models"].map { it.asText() }).containsExactly("DX8000 Pro")
        assertThat(campaign["counts"]["targeted"].asInt()).isEqualTo(2) // групата и файлът все още намират терминалите

        val audit = jdbc.sql("SELECT new_value::text FROM audit_log WHERE action = 'MODEL_UPDATE' ORDER BY id DESC LIMIT 1")
            .query(String::class.java).single()
        assertThat(audit).contains("DX8000 Pro").contains("\"terminals\": 2")
    }

    @Test
    fun `a model in use cannot be deleted, an unused one can`() {
        val admin = adminSession()
        assertThat(delete(admin, "/api/admin/models/${modelId("DX8000")}").response.status).isEqualTo(400) // терминали

        // Модел само в група на кампания – също се пази.
        val fileId = publishedFile(admin, "APK", "17.3.0", "")
        assertThat(post(admin, "/api/campaigns", """{"name":"APK","fileId":$fileId,"target":{"models":["DX9000"]}}""").response.status).isEqualTo(200)
        assertThat(delete(admin, "/api/admin/models/${modelId("DX9000")}").response.status).isEqualTo(400)

        val created = json(post(admin, "/api/admin/models", """{"name":"DX7000"}"""))
        assertThat(delete(admin, "/api/admin/models/${created["id"].asLong()}").response.status).isEqualTo(200)
        assertThat(json(get(admin, "/api/models")).map { it["name"].asText() }).containsExactly("DX8000", "DX9000")
        assertThat(post(admin, "/api/terminals", """{"sn":"NEW00003","model":"DX7000"}""").response.status).isEqualTo(400)
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE action = 'MODEL_DELETE'").query(Long::class.java).single()).isEqualTo(1)
    }
}
