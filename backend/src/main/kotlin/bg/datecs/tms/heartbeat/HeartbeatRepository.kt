package bg.datecs.tms.heartbeat

import bg.datecs.tms.common.Hashing
import bg.datecs.tms.common.Json
import bg.datecs.tms.common.bool
import bg.datecs.tms.common.int
import bg.datecs.tms.common.obj
import bg.datecs.tms.common.parseInstantLenient
import bg.datecs.tms.common.text
import bg.datecs.tms.config.TmsProperties
import com.fasterxml.jackson.databind.JsonNode
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import java.sql.Types
import java.time.LocalDate
import java.time.ZoneOffset

@Repository
class HeartbeatRepository(private val jdbc: JdbcClient) {

    /**
     * Записва heartbeat. Същото тяло от същия терминал в рамките на 60 s е повторение (retry) и не се записва.
     * Връща true, ако е записан нов ред.
     */
    fun insert(terminalId: Long, body: JsonNode): Boolean {
        val canonical = Json.write(body)
        val hash = Hashing.sha256Hex(canonical)
        val duplicate = jdbc.sql(
            """
            SELECT 1 FROM heartbeat
            WHERE terminal_id = :t AND payload_hash = :h AND received_at > now() - interval '60 seconds'
            LIMIT 1
            """,
        ).param("t", terminalId).param("h", hash).query(Int::class.java).optional().isPresent
        if (duplicate) return false

        // TODO(V1.5): сверка на имената на полетата в deviceState и activity.
        val device = body.obj("deviceState", "device")
        val activity = body.obj("activity")
        jdbc.sql(
            """
            INSERT INTO heartbeat (terminal_id, received_at, battery, charging, comm_type, last_stan, last_txn_at, payload_hash, payload)
            VALUES (:t, now(), :battery, :charging, :comm, :stan, :txn, :h, CAST(:p AS jsonb))
            """,
        )
            .param("t", terminalId)
            .param("battery", device?.int("battery", "batteryLevel", "batteryPercent"), Types.INTEGER)
            .param("charging", device?.bool("charging", "isCharging"), Types.BOOLEAN)
            .param("comm", device?.text("commType", "connectionType", "network", "netType"), Types.VARCHAR)
            .param("stan", activity?.text("lastStan", "stan"), Types.VARCHAR)
            .param("txn", parseInstantLenient(activity?.text("lastTxnTime", "lastTransactionTime", "lastTxnAt", "txnTime")), Types.TIMESTAMP_WITH_TIMEZONE)
            .param("h", hash)
            .param("p", canonical)
            .update()
        return true
    }
}

/** Месечни дялове на heartbeat: създава текущия и следващите 2, изтрива по-старите от retention-days. */
@Component
class HeartbeatPartitionJob(private val jdbc: JdbcClient, private val props: TmsProperties) {
    private val log = LoggerFactory.getLogger(javaClass)

    @EventListener(ApplicationReadyEvent::class)
    fun onStartup() = maintain()

    @Scheduled(cron = "0 15 3 * * *", zone = "UTC")
    fun maintain() {
        val month = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1)
        for (i in 0L..2L) {
            jdbc.sql("SELECT tms_ensure_heartbeat_partition(:d)")
                .param("d", month.plusMonths(i), Types.DATE)
                .query { _, _ -> 0 }.list()
        }
        val dropped = jdbc.sql("SELECT tms_drop_old_heartbeat_partitions(:days)")
            .param("days", props.heartbeat.retentionDays)
            .query(Int::class.java).single()
        if (dropped > 0) log.info("Dropped {} old heartbeat partition(s)", dropped)
    }
}
