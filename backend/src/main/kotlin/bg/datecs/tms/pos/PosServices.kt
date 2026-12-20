package bg.datecs.tms.pos

import bg.datecs.tms.applock.AppLockService
import bg.datecs.tms.common.Json
import bg.datecs.tms.common.int
import bg.datecs.tms.common.obj
import bg.datecs.tms.common.text
import bg.datecs.tms.crypto.SecretCipher
import bg.datecs.tms.heartbeat.HeartbeatRepository
import bg.datecs.tms.rkl.RklRepository
import bg.datecs.tms.terminal.ReportedVersions
import bg.datecs.tms.terminal.TerminalRepository
import bg.datecs.tms.terminal.TerminalStatus
import bg.datecs.tms.update.CampaignRepository
import bg.datecs.tms.update.OfferService
import com.fasterxml.jackson.databind.JsonNode
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.Types

/** SN на терминала от тялото на заявка (terminal.sn или sn на първо ниво). */
fun snFrom(body: JsonNode): String? =
    body.obj("terminal")?.text("sn", "serialNumber", "terminalSn") ?: body.text("sn", "serialNumber", "terminalSn")

/** Heartbeat 2: POST {apiPath}/saveHB. Отговорът е текст с <GS>. */
@Service
class HeartbeatService(
    private val terminals: TerminalRepository,
    private val heartbeats: HeartbeatRepository,
    private val rkl: RklRepository,
    private val offers: OfferService,
    private val appLock: AppLockService,
) {
    @Transactional
    fun save(sn: String, body: JsonNode, ip: String?): String {
        val t = terminals.findBySn(sn)
            ?: return HeartbeatReply.format(HeartbeatReply.UNKNOWN_TERMINAL, "Unknown terminal")
        terminals.touch(t.id, ip)
        val reported = ReportedVersions.from(body.obj("versions"))
        val known = reported.orElse(terminals.storedVersions(t.id))
        terminals.saveVersions(t.id, reported)
        if (heartbeats.insert(t.id, body)) appLock.storeEvents(t.id, body)
        body.obj("rkl")?.let { rkl.report(t.id, it) }

        return when {
            t.status == TerminalStatus.BLOCKED.name -> HeartbeatReply.format(HeartbeatReply.BLOCKED, "Terminal is blocked")
            t.status in TerminalStatus.OUT_OF_SERVICE -> HeartbeatReply.format(HeartbeatReply.UNKNOWN_TERMINAL, "Terminal is not in service")
            t.status in TerminalStatus.WAREHOUSE -> HeartbeatReply.format(HeartbeatReply.OK, "OK")
            // UAY и при чакащ RKL – autoRkl идва само в checkVer, а UAY го предизвиква веднага.
            // ... и при по-нова парола за App Lock от докладваната versions.appLockVersion.
            t.merchant != null && (offers.offersFor(t, known).isNotEmpty() || rkl.pendingFor(t.id) != null ||
                appLock.newerThanReported(t.id, body)) ->
                HeartbeatReply.format(HeartbeatReply.UPDATE_AVAILABLE, "Update available")
            else -> HeartbeatReply.format(HeartbeatReply.OK, "OK")
        }
    }
}

/** Резултат от обновяване: POST /sxtms/online/tms/{sn}/upResult, form поле message. */
@Service
class UpResultService(
    private val terminals: TerminalRepository,
    private val campaigns: CampaignRepository,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional
    fun handle(sn: String, message: String?): Map<String, Any?> {
        val t = terminals.findBySn(sn) ?: return retOnly(RetCode.INVT, "Unknown terminal")
        // TODO(V1.5): форматът на message. Приемаме JSON; ако не е JSON – целият текст е резултатът.
        val node = Json.parseOrNull(message)
        val app = node?.text("appIdentifier", "appId", "app")?.uppercase()
        val version = node?.text("appNewVer", "version", "appVer", "newVer")
        val result = (node?.text("result", "upResult", "status", "retCode") ?: message?.trim())?.uppercase()
        val state = if (result in SUCCESS_VALUES) "SUCC" else "FAIL"
        val duration = node?.int("upDuration", "duration")
        val desc = node?.text("desc", "description", "msg", "message") ?: if (node == null) message?.take(1000) else null

        val row = campaigns.updatesFor(t.id).firstOrNull { r ->
            (app == null || r.appIdentifier == app) && (version == null || r.version == version)
        }
        if (row == null) {
            log.warn("upResult from {} without matching campaign: app={} version={} result={}", sn, app, version, result)
            return retOnly(RetCode.SUCC, "Success")
        }
        // Идемпотентност: повторен еднакъв резултат не променя статуса.
        if (row.state != state || row.upDuration != duration || row.description != desc) {
            campaigns.setResult(row.campaignId, t.id, state, duration, desc)
        }
        return retOnly(RetCode.SUCC, "Success")
    }

    private companion object {
        val SUCCESS_VALUES = setOf("SUCC", "SUCCESS", "OK", "0", "TRUE")
    }
}

/** Регистрация (Fiserv DID): POST /sxtms/online/tms/registration. */
@Service
class RegistrationService(
    private val terminals: TerminalRepository,
    private val cipher: SecretCipher,
) {
    @Transactional
    fun register(body: JsonNode): Map<String, Any?> {
        // TODO(V1.5): точният формат на заявката и отговора.
        val sn = snFrom(body) ?: return retOnly(RetCode.FAIL, "Missing sn")
        val t = terminals.findBySn(sn) ?: return retOnly(RetCode.INVT, "Unknown terminal")
        val did = body.text("did", "datawireId", "DID") ?: body.obj("terminal")?.text("did", "datawireId")
        if (did != null) terminals.putSecret(t.id, SecretKind.FISERV_DID.name, cipher.encrypt(did))
        return retOnly(RetCode.SUCC, "Success")
    }
}

/** Отчет: POST /sxtms/online/tms/zenData, form поле data. Пази се суров. */
@Service
class ZenDataService(
    private val jdbc: JdbcClient,
    private val terminals: TerminalRepository,
) {
    @Transactional
    fun store(data: String?): Map<String, Any?> {
        if (data.isNullOrBlank()) return retOnly(RetCode.FAIL, "Missing data")
        val sn = Json.parseOrNull(data)?.let(::snFrom)
        val terminalId = sn?.let { terminals.findBySn(it)?.id }
        jdbc.sql("INSERT INTO terminal_report (terminal_id, sn, data) VALUES (:t, :sn, :d)")
            .param("t", terminalId, Types.BIGINT)
            .param("sn", sn, Types.VARCHAR)
            .param("d", data)
            .update()
        return retOnly(RetCode.SUCC, "Success")
    }
}
