package bg.datecs.tms.rkl

import bg.datecs.tms.common.text
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.Types
import java.util.UUID

val RKL_STATUSES = setOf("PENDING", "IN_PROGRESS", "SUCCESS", "TIMEOUT", "ERROR", "NO_PKI", "INTERRUPTED")

/**
 * RKL (F6). Нова заявка -> следващият checkVer връща autoRkl=true + rklRequestId,
 * докато терминалът не докладва резултат в rkl на heartbeat. Нов опит = нов requestId.
 */
@Repository
class RklRepository(private val jdbc: JdbcClient) {

    fun create(terminalId: Long, requestedBy: Long?): String {
        val id = UUID.randomUUID().toString()
        jdbc.sql("INSERT INTO rkl_request (id, terminal_id, requested_by) VALUES (:id, :t, :u)")
            .param("id", id).param("t", terminalId).param("u", requestedBy, Types.BIGINT).update()
        return id
    }

    /** Заявка, която чака терминала (още няма отчет). Заявки по-стари от 7 дни не се изпращат. */
    fun pendingFor(terminalId: Long): String? = jdbc.sql(
        """
        SELECT id FROM rkl_request
        WHERE terminal_id = :t AND reported_at IS NULL AND status = 'PENDING' AND created_at > now() - interval '7 days'
        ORDER BY created_at DESC LIMIT 1
        """,
    ).param("t", terminalId).query(String::class.java).optional().orElse(null)

    fun markSent(id: String) {
        jdbc.sql("UPDATE rkl_request SET sent_at = COALESCE(sent_at, now()), attempts = attempts + 1, updated_at = now() WHERE id = :id")
            .param("id", id).update()
    }

    /** Отчет от heartbeat (обект rkl). Повторен еднакъв отчет не променя нищо съществено. */
    fun report(terminalId: Long, rkl: JsonNode): Boolean {
        // TODO(V1.5): сверка на имената на полетата в rkl.
        val id = rkl.text("requestId", "rklRequestId", "id") ?: return false
        val status = rkl.text("status", "rklStatus")?.uppercase()?.takeIf { it in RKL_STATUSES } ?: return false
        return jdbc.sql(
            """
            UPDATE rkl_request
            SET status = :s, error_code = :ec, error_text = :et,
                reported_at = COALESCE(reported_at, now()), updated_at = now()
            WHERE id = :id AND terminal_id = :t
            """,
        )
            .param("s", status)
            .param("ec", rkl.text("errorCode", "errCode", "code"), Types.VARCHAR)
            .param("et", rkl.text("errorText", "errorMessage", "errMsg", "message"), Types.VARCHAR)
            .param("id", id)
            .param("t", terminalId)
            .update() > 0
    }
}
