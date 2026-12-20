package bg.datecs.tms.audit

import bg.datecs.tms.common.Json
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.Types

/**
 * Причина по подразбиране за записите в одита в текущата нишка – напр. „CSV import #12 (stock.csv), line 5“,
 * за да се вижда откъде идва промяна, направена от импорт.
 */
object AuditContext {
    private val current = ThreadLocal<String?>()

    fun <T> withReason(reason: String, block: () -> T): T {
        val previous = current.get()
        current.set(reason)
        try {
            return block()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    fun reason(): String? = current.get()
}

/** Одит лог: кой, кога, какво, стара и нова стойност (без тайни и пароли), причина. */
@Repository
class AuditWriter(private val jdbc: JdbcClient) {
    fun write(
        userId: Long?,
        orgId: Long?,
        action: String,
        entityType: String,
        entityId: String?,
        oldValue: Map<String, Any?>? = null,
        newValue: Map<String, Any?>? = null,
        reason: String? = null,
        ip: String? = null,
    ) {
        jdbc.sql(
            """
            INSERT INTO audit_log (user_id, organization_id, action, entity_type, entity_id, old_value, new_value, reason, source_ip)
            VALUES (:u, :o, :a, :et, :e, CAST(:ov AS jsonb), CAST(:nv AS jsonb), :r, :ip)
            """,
        ).param("u", userId, Types.BIGINT).param("o", orgId, Types.BIGINT).param("a", action).param("et", entityType)
            .param("e", entityId, Types.VARCHAR)
            .param("ov", oldValue?.let(Json::write), Types.VARCHAR).param("nv", newValue?.let(Json::write), Types.VARCHAR)
            .param("r", reason ?: AuditContext.reason(), Types.VARCHAR).param("ip", ip, Types.VARCHAR).update()
    }
}
