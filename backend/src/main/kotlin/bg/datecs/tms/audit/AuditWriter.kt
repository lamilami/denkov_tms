package bg.datecs.tms.audit

import bg.datecs.tms.common.Json
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.Types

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
            .param("r", reason, Types.VARCHAR).param("ip", ip, Types.VARCHAR).update()
    }
}
