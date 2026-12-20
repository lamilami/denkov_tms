package bg.datecs.tms

import bg.datecs.tms.web.ImportService
import com.fasterxml.jackson.databind.JsonNode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpSession
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart

/** CSV импорт: проверка без запис, прилагане, пропускане на грешни редове, тайни, права, изтичане. */
class ImportTest : WebTestBase() {
    @Autowired lateinit var imports: ImportService

    // ---------- помощни ----------

    private fun upload(s: MockHttpSession, type: String, csv: String, org: Long? = null, name: String = "import.csv"): MvcResult =
        mvc.perform(
            multipart("/api/imports").file(MockMultipartFile("file", name, "text/csv", csv.toByteArray(Charsets.UTF_8)))
                .param("type", type).apply { if (org != null) param("organizationId", org.toString()) }
                .session(s).with(csrf()),
        ).andReturn()

    private fun job(s: MockHttpSession, type: String, csv: String): JsonNode {
        val r = upload(s, type, csv)
        assertThat(r.response.status).`as`(r.response.contentAsString).isEqualTo(200)
        return json(r)
    }

    private fun rows(j: JsonNode) = j["rows"].associate { it["line"].asInt() to it }

    private fun count(sql: String) = jdbc.sql(sql).query(Long::class.java).single()

    private fun checkVer(sn: String) = json(
        mvc.post("$API/$sn/checkVer") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_JSON
            content = withSn(fixture("checkVer.json"), sn)
        }.andReturn(),
    )

    // ---------- терминали в склада ----------

    @Test
    fun `stock import is checked without writing, then applied skipping the bad rows`() {
        val dist = distributor()
        user("mm", "MERCHANT_MANAGER", dist)
        val s = login("mm")
        val csv = "serial_number;model;environment;purchase_order\nnewa0001;DX8000;prod;PO-1\nNEWA0002;DX8000;;PO-1\nNEWA0001;DX8000;;\nx;DX8000;;\n"

        val j = job(s, "TERMINALS_STOCK", csv)
        assertThat(j["status"].asText()).isEqualTo("VALIDATED")
        assertThat(j["total"].asInt()).isEqualTo(4)
        assertThat(j["errors"].asInt()).isEqualTo(2)
        val r = rows(j)
        assertThat(r[2]!!["status"].asText()).isEqualTo("OK")
        assertThat(r[2]!!["action"].asText()).isEqualTo("Add to stock")
        assertThat(r[4]!!["message"].asText()).contains("line 2")
        assertThat(r[5]!!["message"].asText()).contains("Serial number")
        assertThat(count("SELECT count(*) FROM terminal WHERE sn LIKE 'NEWA%'")).isEqualTo(0) // проверката не записва

        val id = j["id"].asLong()
        assertThat(post(s, "/api/imports/$id/apply", "{}").response.status).isEqualTo(400)
        val applied = json(post(s, "/api/imports/$id/apply", """{"skipErrors":true}"""))
        assertThat(applied["status"].asText()).isEqualTo("APPLIED")
        assertThat(applied["applied"].asInt()).isEqualTo(2)
        assertThat(rows(applied).mapValues { it.value["status"].asText() }).isEqualTo(mapOf(2 to "APPLIED", 3 to "APPLIED", 4 to "SKIPPED", 5 to "SKIPPED"))
        assertThat(
            jdbc.sql("SELECT sn || ':' || status || ':' || environment || ':' || organization_id FROM terminal WHERE sn LIKE 'NEWA%' ORDER BY sn")
                .query(String::class.java).list(),
        ).containsExactly("NEWA0001:IN_STOCK:PRODUCTION:$dist", "NEWA0002:IN_STOCK:PRODUCTION:$dist")
        val reason = jdbc.sql("SELECT reason FROM audit_log WHERE action = 'TERMINAL_CREATE' ORDER BY id LIMIT 1").query(String::class.java).single()
        assertThat(reason).isEqualTo("CSV import #$id (import.csv), line 2")
        assertThat(post(s, "/api/imports/$id/apply", """{"skipErrors":true}""").response.status).isEqualTo(409)

        val errors = get(s, "/api/imports/$id/errors").response.contentAsString
        assertThat(errors.lines().filter { it.isNotBlank() }).hasSize(3) // заглавие + 2 реда
        assertThat(errors).contains("error").contains("line 5:")
        assertThat(json(get(s, "/api/imports"))["items"].map { it["id"].asLong() }).containsExactly(id)
    }

    // ---------- мърчанти ----------

    @Test
    fun `merchant import creates merchants with locations, updates only what changed`() {
        val dist = distributor()
        user("mm", "MERCHANT_MANAGER", dist)
        val s = login("mm")
        val csv = "MID,Name,MCC,Location,City,Time zone\n" +
            "M1,Shop One,5812,Main,Austin,America/Chicago\n" +
            "M1,,,\"Second, Store\",Dallas,\n" +
            "M2,Shop Two,58,Main,,\n" +
            "M3,,,,,\n"
        val j = job(s, "MERCHANTS", csv)
        val r = rows(j)
        assertThat(r[2]!!["action"].asText()).isEqualTo("Create merchant; Add location Main")
        assertThat(r[3]!!["action"].asText()).isEqualTo("Add location Second, Store")
        assertThat(r[4]!!["message"].asText()).contains("MCC")
        assertThat(r[5]!!["message"].asText()).contains("Name is required")
        json(post(s, "/api/imports/${j["id"].asLong()}/apply", """{"skipErrors":true}"""))
        assertThat(count("SELECT count(*) FROM location l JOIN merchant m ON m.id = l.merchant_id WHERE m.mid = 'M1' AND m.organization_id = $dist")).isEqualTo(2)

        val again = job(s, "MERCHANTS", "mid,name,city,location\nM1,Shop One,Austin,main\nM1,Shop One Renamed,,\n")
        assertThat(rows(again).mapValues { it.value["action"].asText() }).isEqualTo(mapOf(2 to "No changes", 3 to "Update merchant"))
    }

    // ---------- свързване с мърчант ----------

    @Test
    fun `assign import sets TID, own fields and secrets, links terminals and keeps secrets out of storage`() {
        val dist = distributor()
        user("mm", "MERCHANT_MANAGER", dist)
        val s = login("mm")
        val m = json(post(s, "/api/merchants", """{"mid":"555000333","name":"Cafe"}"""))
        post(s, "/api/merchants/${m["id"].asLong()}/locations", """{"name":"Main"}""")
        for (sn in listOf("S0000001", "S0000002")) {
            id("INSERT INTO terminal (sn, organization_id, model, status) VALUES ('$sn', $dist, 'DX8000', 'IN_STOCK') RETURNING id")
        }
        val csv = "serial_number,mid,tid,profile,field:terminalNumber,secret:TSYS_AUTH_CODE\n" +
            "S0000001,555000333,00000011,TSYS default,0011,SECRET-AAAA\n" +
            "S0000002,555000333,00000011,TSYS default,0012,SECRET-BBBB\n" +
            "S0000009,555000333,00000013,,,\n" +
            "TSYS0001,555000333,00000014,,,\n" // терминал на друга организация
        val j = job(s, "TERMINALS_ASSIGN", csv)
        val r = rows(j)
        assertThat(r[2]!!["action"].asText()).isEqualTo("Assign to 555000333 / Main, TID 00000011, 1 secret(s)")
        assertThat(r[3]!!["message"].asText()).contains("TID 00000011")
        assertThat(r[4]!!["message"].asText()).contains("Unknown terminal")
        assertThat(j["hasSecrets"].asBoolean()).isTrue()

        // Тайните не се пазят открито – нито в редовете, нито във файла за проследимост.
        val stored = jdbc.sql("SELECT data::text FROM import_row WHERE job_id = ${j["id"].asLong()}").query(String::class.java).list().joinToString()
        assertThat(stored).doesNotContain("SECRET-AAAA").contains("TSYS_AUTH_CODE")
        val file = get(s, "/api/imports/${j["id"].asLong()}/file").response.contentAsString
        assertThat(file).doesNotContain("SECRET-AAAA").contains("***")

        json(post(s, "/api/imports/${j["id"].asLong()}/apply", """{"skipErrors":true}"""))
        val cv = checkVer("S0000001")
        assertThat(cv["retCode"].asText()).isEqualTo("SUCC")
        assertThat(cv["configuration"]["processorConfig"]["authenticationCode"].asText()).isEqualTo("SECRET-AAAA")
        assertThat(cv["configuration"]["processorConfig"]["terminalNumber"].asText()).isEqualTo("0011")
        assertThat(cv["configuration"]["merchant"]["tid"].asText()).isEqualTo("00000011")
        assertThat(checkVer("S0000002")["retCode"].asText()).isEqualTo("NYAS")
        assertThat(jdbc.sql("SELECT count(*) FROM import_row WHERE data->'secrets' IS NOT NULL").query(Long::class.java).single()).isEqualTo(0)
    }

    // ---------- права, колони, изтичане ----------

    @Test
    fun `columns are checked, roles and organizations are enforced, unconfirmed imports expire`() {
        val dist = distributor()
        user("mm", "MERCHANT_MANAGER", dist)
        val s = login("mm")
        val bad = upload(s, "TERMINALS_STOCK", "serial_numbr,model\nA,B\n")
        assertThat(bad.response.status).isEqualTo(400)
        assertThat(json(bad)["error"].asText()).contains("Unknown column(s): serial_numbr")
        assertThat(json(upload(s, "TERMINALS_ASSIGN", "serial_number,tid\nA,1\n"))["error"].asText()).contains("Missing required column(s): mid")
        assertThat(upload(s, "TERMINALS_STOCK", "serial_number\n").response.status).isEqualTo(400)
        assertThat(upload(s, "TERMINALS_STOCK", "serial_number\nNEWB0001\n", org = orgId).response.status).isEqualTo(403)

        user("v", "VIEWER", dist)
        assertThat(upload(login("v"), "TERMINALS_STOCK", "serial_number\nNEWB0001\n").response.status).isEqualTo(403)

        val j = job(s, "TERMINALS_ASSIGN", "serial_number,mid,tid,secret:FISERV_DID\nX0000001,1,1,DID-123\n")
        val id = j["id"].asLong()
        user("other", "MERCHANT_MANAGER", distributor("Other"))
        assertThat(get(login("other"), "/api/imports/$id").response.status).isEqualTo(404)

        jdbc.sql("UPDATE import_job SET created_at = now() - interval '25 hours' WHERE id = $id").update()
        imports.expire()
        assertThat(json(get(s, "/api/imports/$id"))["status"].asText()).isEqualTo("EXPIRED")
        assertThat(count("SELECT count(*) FROM import_row WHERE data->'secrets' IS NOT NULL")).isEqualTo(0)
        assertThat(post(s, "/api/imports/$id/apply", """{"skipErrors":true}""").response.status).isEqualTo(409)

        val template = get(s, "/api/imports/templates/TERMINALS_ASSIGN").response
        assertThat(template.contentType).startsWith("text/csv")
        assertThat(template.contentAsString).contains("serial_number,mid,location,tid")
    }
}
