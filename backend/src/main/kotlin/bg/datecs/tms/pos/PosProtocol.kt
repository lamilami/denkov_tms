package bg.datecs.tms.pos

import bg.datecs.tms.common.putNotNull

/**
 * Константи и формати на договора TMS POS API V1.5.
 * Всичко, означено с TODO(V1.5), е предположение и трябва да се свери с официалния документ
 * (TMS POS API Integration V1.5, 09.11.2026), с datecs_tms/docs/tms-flow.md и с лог от реален сървър.
 * Списъкът е в docs/pos-api-assumptions.md.
 */
enum class RetCode {
    SUCC, NCAV, INVT, NYAS, BLOCKED, INVALID_PROCESSOR, INVALID_MERCHANT_ID, INVALID_TERMINAL_ID, FAIL,

    /** App Lock: baseVersion не съвпада (предложено име, tms-app-lock-backend-spec.md 4.2). */
    VERSION_CONFLICT,
}

fun retOnly(code: RetCode, message: String): Map<String, Any?> =
    linkedMapOf("retCode" to code.name, "retMsg" to message)

/** Ключ в processorConfig за всеки вид тайна. TODO(V1.5): точните имена от документа. */
enum class SecretKind(val jsonKey: String) {
    TSYS_AUTH_CODE("authenticationCode"),
    TSYS_FACTOR1("factor1"),
    TSYS_FACTOR2("factor2"),
    FISERV_DID("did"),
    TSYS_GENKEY("genKey"),
    ;

    companion object {
        fun of(name: String): SecretKind? = entries.firstOrNull { it.name == name }
    }
}

/**
 * Отговор на saveHB: текст с разделител <GS> (0x1D), както го чете TmsUtils.parseTerminalStatusResponse.
 * TODO(V1.5): пълният ред на полетата и всички кодове освен TSY и UAY са отворен въпрос в заданието.
 * Засега: <статус><GS><съобщение>.
 */
object HeartbeatReply {
    const val GS = '\u001D'

    /** Терминалът е блокиран – BlueServ показва блокирането на Welcome екрана. */
    const val BLOCKED = "TSY"

    /** Има обновление (или чакащ RKL) – терминалът прави фонов checkVer. */
    const val UPDATE_AVAILABLE = "UAY"

    /** TODO(V1.5): кодът за "всичко е наред". */
    const val OK = "OK"

    /** TODO(V1.5): кодът за непознат SN. */
    const val UNKNOWN_TERMINAL = "INVT"

    fun format(status: String, message: String): String = "$status$GS$message"
}

/** Помощник за подреден Map без null стойности. */
fun ordered(vararg pairs: Pair<String, Any?>): LinkedHashMap<String, Any?> {
    val m = LinkedHashMap<String, Any?>()
    for ((k, v) in pairs) m.putNotNull(k, v)
    return m
}
