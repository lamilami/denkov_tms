package bg.datecs.tms

import bg.datecs.tms.pos.HeartbeatReply
import bg.datecs.tms.rkl.RklRepository
import bg.datecs.tms.update.PackageStorage
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat

class PosContractTest : PosTestBase() {
    @Autowired lateinit var storage: PackageStorage
    @Autowired lateinit var rkl: RklRepository

    private val mapper = jacksonObjectMapper()

    // ---------- помощни ----------

    private fun checkVer(sn: String, body: String = withSn(fixture("checkVer.json"), sn)): JsonNode {
        val r = mvc.post("$API/$sn/checkVer") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }.andReturn()
        assertThat(r.response.status).isEqualTo(200)
        return mapper.readTree(r.response.contentAsString)
    }

    private fun saveHb(sn: String, body: String = withSn(fixture("saveHB.json"), sn)): List<String> {
        val r = mvc.post("$API/saveHB") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }.andReturn()
        assertThat(r.response.status).isEqualTo(200)
        return r.response.contentAsString.split(HeartbeatReply.GS)
    }

    private fun upResult(sn: String, message: String): JsonNode {
        val r = mvc.post("/sxtms/online/tms/$sn/upResult") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_FORM_URLENCODED
            param("message", message)
        }.andReturn()
        assertThat(r.response.status).isEqualTo(200)
        return mapper.readTree(r.response.contentAsString)
    }

    private fun publishApk(version: String, content: ByteArray, target: String = """{"sns":["TSYS0001"]}"""): Long {
        val f = Files.createTempFile("apk", ".apk")
        Files.write(f, content)
        val fileId = storage.register(f, "APK", version, null, publish = true)
        return id(
            "INSERT INTO campaign (name, package_file_id, target, status) VALUES ('apk-$version', $fileId, '$target', 'ACTIVE') RETURNING id",
        )
    }

    private fun updateState(campaignId: Long, terminalId: Long): String? =
        jdbc.sql("SELECT state FROM terminal_update WHERE campaign_id = :c AND terminal_id = :t")
            .param("c", campaignId).param("t", terminalId).query(String::class.java).optional().orElse(null)

    // ---------- serverstatus / auth ----------

    @Test
    fun `serverstatus answers without auth`() {
        val r = mvc.get("/sxtms/online/tms/serverstatus").andReturn()
        assertThat(r.response.status).isEqualTo(200)
        assertThat(mapper.readTree(r.response.contentAsString)["status"].asText()).isEqualTo("UP")
    }

    @Test
    fun `POST without the static Authorization is rejected`() {
        val r = mvc.post("$API/TSYS0001/checkVer") { content = withSn(fixture("checkVer.json"), "TSYS0001") }.andReturn()
        assertThat(r.response.status).isEqualTo(401)
    }

    // ---------- checkVer ----------

    @Test
    fun `checkVer unknown SN gives INVT`() {
        assertThat(checkVer("NOPE0001")["retCode"].asText()).isEqualTo("INVT")
    }

    @Test
    fun `checkVer TSYS returns configuration with decrypted secret`() {
        val r = checkVer("TSYS0001")
        assertThat(r["retCode"].asText()).isEqualTo("SUCC")
        val cfg = r["configuration"]
        assertThat(cfg["processor"].asText()).isEqualTo("TSYS")
        assertThat(cfg["merchant"]["mid"].asText()).isEqualTo("887000003193")
        assertThat(cfg["merchant"]["tid"].asText()).isEqualTo("00000001")
        assertThat(cfg["merchant"]["zip"].asText()).isEqualTo("80202")
        assertThat(cfg["processorConfig"]["bin"].asText()).isEqualTo("999991")
        assertThat(cfg["processorConfig"]["terminalNumber"].asText()).isEqualTo("0001")
        assertThat(cfg["processorConfig"]["authenticationCode"].asText()).isEqualTo("AUTH-1234")
        assertThat(r["xparams"]["heartInterval"].asInt()).isEqualTo(15)
        assertThat(r["xparams"]["autoRkl"].asBoolean()).isFalse()
        assertThat(r["appInfos"].size()).isZero()

        val apk = jdbc.sql("SELECT apk FROM terminal_versions WHERE terminal_id = :t").param("t", tsysId)
            .query(String::class.java).single()
        assertThat(apk).isEqualTo("17.0.0")
    }

    @Test
    fun `checkVer Fiserv RDA075 returns DID and tolerates variant field names`() {
        val r = checkVer("FISV0001", withSn(fixture("checkVer-tolerant.json"), "FISV0001"))
        assertThat(r["retCode"].asText()).isEqualTo("SUCC")
        val pc = r["configuration"]["processorConfig"]
        assertThat(r["configuration"]["processor"].asText()).isEqualTo("FISERV")
        assertThat(pc["tppId"].asText()).isEqualTo("RDA075")
        assertThat(pc["did"].asText()).isEqualTo("00012345678901234567")
    }

    @Test
    fun `checkVer reports BLOCKED, NYAS and INVALID_TERMINAL_ID without configuration`() {
        jdbc.sql("UPDATE terminal SET status = 'BLOCKED' WHERE id = $tsysId").update()
        checkVer("TSYS0001").also {
            assertThat(it["retCode"].asText()).isEqualTo("BLOCKED")
            assertThat(it.has("configuration")).isFalse()
        }

        jdbc.sql("UPDATE terminal SET location_id = NULL WHERE id = $fiservId").update()
        assertThat(checkVer("FISV0001")["retCode"].asText()).isEqualTo("NYAS")

        jdbc.sql("UPDATE terminal SET status = 'ACTIVE', tid = NULL WHERE id = $tsysId").update()
        assertThat(checkVer("TSYS0001")["retCode"].asText()).isEqualTo("INVALID_TERMINAL_ID")
    }

    // ---------- saveHB ----------

    @Test
    fun `saveHB is GS separated text, stores heartbeat and dedupes retries`() {
        val parts = saveHb("TSYS0001")
        assertThat(parts).hasSize(2)
        assertThat(parts[0]).isEqualTo(HeartbeatReply.OK)
        saveHb("TSYS0001") // същото тяло веднага = повторение
        val rows = jdbc.sql("SELECT battery, charging, comm_type, last_stan FROM heartbeat WHERE terminal_id = :t")
            .param("t", tsysId).query { rs, _ -> listOf(rs.getInt(1), rs.getBoolean(2), rs.getString(3), rs.getString(4)) }.list()
        assertThat(rows).containsExactly(listOf(87, true, "WIFI", "000123"))
    }

    @Test
    fun `saveHB returns TSY for a blocked terminal`() {
        jdbc.sql("UPDATE terminal SET status = 'BLOCKED' WHERE id = $tsysId").update()
        assertThat(saveHb("TSYS0001")[0]).isEqualTo(HeartbeatReply.BLOCKED)
    }

    // ---------- обновяване: кампания -> checkVer -> сваляне -> upResult ----------

    @Test
    fun `campaign flow - UAY, appInfos, ranged download, upResult SUCC idempotent`() {
        val content = ByteArray(300_000) { (it % 251).toByte() }
        val campaign = publishApk("17.0.1", content)

        assertThat(saveHb("TSYS0001")[0]).isEqualTo(HeartbeatReply.UPDATE_AVAILABLE)
        assertThat(saveHb("FISV0001")[0]).isEqualTo(HeartbeatReply.OK) // не е в групата

        val info = checkVer("TSYS0001")["appInfos"].single()
        assertThat(info["appIdentifier"].asText()).isEqualTo("APK")
        assertThat(info["appNewVer"].asText()).isEqualTo("17.0.1")
        assertThat(info["fileSize"].asLong()).isEqualTo(content.size.toLong())
        assertThat(info["paramMd5"].asText()).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(content)))
        val url = info["appDownURL"].asText()
        assertThat(url).startsWith("https://tms.test/sxtms/online/tms/download/").endsWith(".apk")
        assertThat(updateState(campaign, tsysId)).isEqualTo("OFFERED")

        // Същият токен при повторен checkVer (възобновяване).
        assertThat(checkVer("TSYS0001")["appInfos"][0]["appDownURL"].asText()).isEqualTo(url)

        val path = url.removePrefix("https://tms.test")
        val part: MvcResult = mvc.get(path) { header(HttpHeaders.RANGE, "bytes=0-99999") }.andReturn()
        assertThat(part.response.status).isEqualTo(206)
        assertThat(part.response.contentAsByteArray).isEqualTo(content.copyOfRange(0, 100_000))
        assertThat(updateState(campaign, tsysId)).isEqualTo("OFFERED")

        val rest = mvc.get(path) { header(HttpHeaders.RANGE, "bytes=100000-") }.andReturn()
        assertThat(rest.response.status).isEqualTo(206)
        assertThat(rest.response.contentAsByteArray).isEqualTo(content.copyOfRange(100_000, content.size))
        assertThat(updateState(campaign, tsysId)).isEqualTo("DOWNLOADED")

        val full = mvc.get(path).andReturn()
        assertThat(full.response.status).isEqualTo(200)
        assertThat(full.response.getHeader(HttpHeaders.CONTENT_LENGTH)).isEqualTo(content.size.toString())

        assertThat(upResult("TSYS0001", fixture("upResult-succ.json"))["retCode"].asText()).isEqualTo("SUCC")
        assertThat(upResult("TSYS0001", fixture("upResult-succ.json"))["retCode"].asText()).isEqualTo("SUCC")
        assertThat(updateState(campaign, tsysId)).isEqualTo("SUCC")
        val duration = jdbc.sql("SELECT up_duration FROM terminal_update WHERE campaign_id = $campaign").query(Int::class.java).single()
        assertThat(duration).isEqualTo(42)

        // Терминалът вече е на 17.0.1 -> няма какво да се предложи.
        val after = withSn(fixture("checkVer.json"), "TSYS0001").replace("\"apk\": \"17.0.0\"", "\"apk\": \"17.0.1\"")
        assertThat(checkVer("TSYS0001", after)["appInfos"].size()).isZero()
    }

    @Test
    fun `failed update is not offered again`() {
        val campaign = publishApk("17.0.2", ByteArray(10) { 1 })
        checkVer("TSYS0001")
        upResult("TSYS0001", """{"appIdentifier":"APK","appNewVer":"17.0.2","result":"FAIL","desc":"bad signature"}""")
        assertThat(updateState(campaign, tsysId)).isEqualTo("FAIL")
        assertThat(checkVer("TSYS0001")["appInfos"].size()).isZero()
        assertThat(saveHb("TSYS0001")[0]).isEqualTo(HeartbeatReply.OK)
    }

    @Test
    fun `invalid download token is 404`() {
        assertThat(mvc.get("/sxtms/online/tms/download/nope/x.apk").andReturn().response.status).isEqualTo(404)
    }

    // ---------- RKL ----------

    @Test
    fun `RKL request is delivered in checkVer until the heartbeat reports a result`() {
        val requestId = rkl.create(tsysId, null)
        assertThat(saveHb("TSYS0001")[0]).isEqualTo(HeartbeatReply.UPDATE_AVAILABLE)

        val x = checkVer("TSYS0001")["xparams"]
        assertThat(x["autoRkl"].asBoolean()).isTrue()
        assertThat(x["rklRequestId"].asText()).isEqualTo(requestId)

        saveHb("TSYS0001", withSn(fixture("saveHB-rkl.json"), "TSYS0001").replace("__RKL__", requestId))
        val status = jdbc.sql("SELECT status FROM rkl_request WHERE id = :id").param("id", requestId).query(String::class.java).single()
        assertThat(status).isEqualTo("SUCCESS")
        assertThat(checkVer("TSYS0001")["xparams"]["autoRkl"].asBoolean()).isFalse()
    }

    // ---------- registration / zenData ----------

    @Test
    fun `registration stores Fiserv DID encrypted and checkVer returns it`() {
        val r = mvc.post("/sxtms/online/tms/registration") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_JSON
            content = withSn(fixture("registration.json"), "FISV0001")
        }.andReturn()
        assertThat(mapper.readTree(r.response.contentAsString)["retCode"].asText()).isEqualTo("SUCC")
        assertThat(checkVer("FISV0001")["configuration"]["processorConfig"]["did"].asText()).isEqualTo("00099999999999999999")
        val raw = jdbc.sql("SELECT value_encrypted FROM terminal_secret WHERE terminal_id = $fiservId AND kind = 'FISERV_DID'")
            .query(ByteArray::class.java).single()
        assertThat(String(raw, Charsets.ISO_8859_1)).doesNotContain("00099999999999999999")
    }

    @Test
    fun `zenData is stored raw`() {
        val r = mvc.post("/sxtms/online/tms/zenData") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            contentType = MediaType.APPLICATION_FORM_URLENCODED
            param("data", """{"sn":"TSYS0001","report":"x"}""")
        }.andReturn()
        assertThat(mapper.readTree(r.response.contentAsString)["retCode"].asText()).isEqualTo("SUCC")
        val tid = jdbc.sql("SELECT terminal_id FROM terminal_report").query(Long::class.java).single()
        assertThat(tid).isEqualTo(tsysId)
    }

    // ---------- rate limit ----------

    @Test
    fun `more than 60 requests per minute for one SN are refused`() {
        // Прозорецът е календарна минута: 61-те заявки не трябва да попаднат в две минути.
        val second = (System.currentTimeMillis() / 1000) % 60
        if (second >= 45) Thread.sleep((61 - second) * 1000)
        repeat(60) { checkVer("TSYS0001") }
        val r = mvc.post("$API/TSYS0001/checkVer") {
            header(HttpHeaders.AUTHORIZATION, AUTH)
            content = withSn(fixture("checkVer.json"), "TSYS0001")
        }.andReturn()
        assertThat(r.response.status).isEqualTo(429)
    }
}
