package bg.datecs.tms.pos

import bg.datecs.tms.applock.AppLockService
import bg.datecs.tms.common.Json
import bg.datecs.tms.common.obj
import bg.datecs.tms.common.putNotNull
import bg.datecs.tms.crypto.SecretCipher
import bg.datecs.tms.rkl.RklRepository
import bg.datecs.tms.terminal.MerchantInfo
import bg.datecs.tms.terminal.ReportedVersions
import bg.datecs.tms.terminal.TerminalContext
import bg.datecs.tms.terminal.TerminalRepository
import bg.datecs.tms.terminal.TerminalStatus
import bg.datecs.tms.update.CampaignRepository
import bg.datecs.tms.update.DownloadService
import bg.datecs.tms.update.OfferService
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * Check Version 2: POST {apiPath}/{sn}/checkVer.
 * Връща retCode, retMsg, appInfos[], configuration, xparams и appLock (ако има парола).
 * Терминалът записва конфигурацията само при SUCC.
 */
@Service
class CheckVerService(
    private val terminals: TerminalRepository,
    private val offers: OfferService,
    private val campaigns: CampaignRepository,
    private val downloads: DownloadService,
    private val rkl: RklRepository,
    private val cipher: SecretCipher,
    private val appLock: AppLockService,
) {

    @Transactional
    fun checkVer(sn: String, body: JsonNode, ip: String?): Map<String, Any?> {
        val t = terminals.findBySn(sn) ?: return retOnly(RetCode.INVT, "Unknown terminal")
        terminals.touch(t.id, ip)
        val reported = ReportedVersions.from(body.obj("versions"))
        val known = reported.orElse(terminals.storedVersions(t.id))
        terminals.saveVersions(t.id, reported)

        when (t.status) {
            TerminalStatus.BLOCKED.name -> return retOnly(RetCode.BLOCKED, "Terminal is blocked")
            in TerminalStatus.OUT_OF_SERVICE -> return retOnly(RetCode.INVT, "Terminal is not in service")
            in TerminalStatus.WAREHOUSE -> return retOnly(RetCode.NYAS, "Terminal is in stock")
        }
        val merchant = t.merchant ?: return retOnly(RetCode.NYAS, "Terminal is not assigned to a merchant")
        val processor = t.effectiveProcessor
        if (processor != "TSYS" && processor != "FISERV") return retOnly(RetCode.INVALID_PROCESSOR, "Invalid processor")
        // appLock идва и при NCAV – паролата трябва да стигне до терминала и без конфигурация.
        val lock = appLock.current(t.id)?.toPos()
        if (t.profileConfigJson == null && Json.toMap(t.terminalConfigJson).isEmpty()) {
            return retOnly(RetCode.NCAV, "No configuration available").toMutableMap().apply { putNotNull("appLock", lock) }
        }
        if (merchant.mid.isBlank()) return retOnly(RetCode.INVALID_MERCHANT_ID, "Invalid merchant id")
        if (t.tid.isNullOrBlank()) return retOnly(RetCode.INVALID_TERMINAL_ID, "Invalid terminal id")

        val appInfos = offers.offersFor(t, known).map { offer ->
            campaigns.markOffered(offer.campaignId, t.id)
            // appUpFlag и priority – както в примера на V1.5 (tms-app-lock-backend-spec.md, 4.1): текст, редът на
            // инсталиране е priority ("1" първи). TODO(V1.5): значението на appUpFlag ≠ "Y".
            ordered(
                "appIdentifier" to offer.file.appIdentifier,
                "appNewVer" to offer.file.version,
                "appUpFlag" to "Y",
                "fileSize" to offer.file.size,
                "appDownURL" to downloads.urlFor(t.id, offer),
                "paramMd5" to offer.file.md5,
                "priority" to offer.priority.toString(),
            )
        }

        val rklRequestId = rkl.pendingFor(t.id)?.also(rkl::markSent)
        val xparams = ordered(
            "heartInterval" to t.heartbeatIntervalMin,
            "autoRkl" to (rklRequestId != null),
            "rklRequestId" to rklRequestId,
        )

        return ordered(
            "retCode" to RetCode.SUCC.name,
            "retMsg" to "Success",
            "appInfos" to appInfos,
            "configuration" to configuration(t, merchant, processor),
            "xparams" to xparams,
            "appLock" to lock,
        )
    }

    private fun configuration(t: TerminalContext, m: MerchantInfo, processor: String): Map<String, Any?> {
        // Шаблонът (F2) + собствените стойности на терминала + разшифрованите тайни.
        val processorConfig = LinkedHashMap<String, Any?>()
        processorConfig.putAll(Json.toMap(t.profileConfigJson))
        processorConfig.putAll(Json.toMap(t.terminalConfigJson))
        for ((kind, encrypted) in terminals.secrets(t.id)) {
            val k = SecretKind.of(kind) ?: continue
            processorConfig[k.jsonKey] = cipher.decrypt(encrypted)
        }

        // TODO(V1.5): имената на полетата в merchant.
        val merchant = ordered(
            "mid" to m.mid,
            "tid" to t.tid,
            "name" to m.name,
            "address" to m.address,
            "city" to m.city,
            "state" to m.state,
            "zip" to m.postalCode,
            "mcc" to m.mcc,
            "currencyCode" to m.currencyCode,
            "countryCode" to m.countryCode,
            "phone" to m.phone,
            "merchantType" to m.merchantType,
            "receiptLine1" to m.receiptLine1,
            "receiptLine2" to m.receiptLine2,
            "qsrLimit" to m.qsrLimit,
            "timezone" to m.timezone,
        )
        return ordered(
            "processor" to processor,
            "merchant" to merchant,
            "processorConfig" to processorConfig,
        )
    }
}
