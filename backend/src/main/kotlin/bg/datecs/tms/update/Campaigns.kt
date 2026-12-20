package bg.datecs.tms.update

import bg.datecs.tms.common.Json
import bg.datecs.tms.common.Versions
import bg.datecs.tms.terminal.ReportedVersions
import bg.datecs.tms.terminal.TerminalContext
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import java.sql.Types

/** Група терминали на кампания. Всички зададени критерии трябва да съвпаднат; без критерии = никой. */
data class CampaignTarget(
    val all: Boolean = false,
    val organizationIds: Set<Long> = emptySet(),
    val models: Set<String> = emptySet(),
    val processors: Set<String> = emptySet(),
    val sns: Set<String> = emptySet(),
) {
    fun matches(t: TerminalContext): Boolean {
        if (all) return true
        if (organizationIds.isEmpty() && models.isEmpty() && processors.isEmpty() && sns.isEmpty()) return false
        return (organizationIds.isEmpty() || t.organizationId in organizationIds) &&
            (models.isEmpty() || models.any { it.equals(t.model, ignoreCase = true) }) &&
            (processors.isEmpty() || processors.any { it.equals(t.effectiveProcessor, ignoreCase = true) }) &&
            (sns.isEmpty() || t.sn in sns)
    }

    companion object {
        fun parse(json: String?): CampaignTarget =
            if (json.isNullOrBlank()) CampaignTarget() else Json.mapper.readValue(json)
    }
}

data class PackageInfo(
    val id: Long,
    val appIdentifier: String,
    val version: String,
    val size: Long,
    val md5: String,
    val storagePath: String,
    val originalName: String?,
    /** PRODUCTION или DEVELOPMENT */
    val environment: String = "PRODUCTION",
    /** Модели, за които е файлът; празно = за всички. */
    val models: List<String> = emptyList(),
) {
    fun fitsModel(model: String?): Boolean = models.isEmpty() || models.any { it.equals(model, ignoreCase = true) }

    /** Име на файла в appDownURL, напр. APK-17.0.1.apk */
    val downloadName: String
        get() {
            val ext = originalName?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() && it.length <= 8 }
            val base = "$appIdentifier-$version".replace(Regex("[^A-Za-z0-9._-]"), "_")
            return if (ext != null) "$base.${ext.replace(Regex("[^A-Za-z0-9]"), "")}" else base
        }
}

/** priority – редът на инсталиране, който терминалът получава в appInfos (1 = първи). */
data class ActiveCampaign(val id: Long, val target: CampaignTarget, val file: PackageInfo, val priority: Int = 1)

data class Offer(val campaignId: Long, val file: PackageInfo, val priority: Int = 1)

data class UpdateRow(
    val campaignId: Long,
    val appIdentifier: String,
    val version: String,
    val state: String,
    val upDuration: Int?,
    val description: String?,
)

@Repository
class CampaignRepository(private val jdbc: JdbcClient) {

    /** Активни кампании с публикуван файл, най-новите първи. */
    fun active(): List<ActiveCampaign> = jdbc.sql(
        """
        SELECT c.id AS c_id, c.target::text AS target, c.priority,
               f.id, f.app_identifier, f.version, f.size, f.md5, f.storage_path, f.original_name, f.environment, f.models::text AS models
        FROM campaign c JOIN package_file f ON f.id = c.package_file_id
        WHERE c.status = 'ACTIVE' AND c.starts_at <= now() AND f.status = 'PUBLISHED'
        ORDER BY c.starts_at DESC, c.id DESC
        """,
    ).query { rs, _ ->
        ActiveCampaign(
            id = rs.getLong("c_id"),
            target = CampaignTarget.parse(rs.getString("target")),
            file = PackageInfo(
                rs.getLong("id"), rs.getString("app_identifier"), rs.getString("version"), rs.getLong("size"),
                rs.getString("md5"), rs.getString("storage_path"), rs.getString("original_name"), rs.getString("environment"),
                Json.mapper.readValue(rs.getString("models")),
            ),
            priority = rs.getInt("priority"),
        )
    }.list()

    fun updatesFor(terminalId: Long): List<UpdateRow> = jdbc.sql(
        """
        SELECT tu.campaign_id, f.app_identifier, f.version, tu.state, tu.up_duration, tu.description
        FROM terminal_update tu
                 JOIN campaign c ON c.id = tu.campaign_id
                 JOIN package_file f ON f.id = c.package_file_id
        WHERE tu.terminal_id = :t
        ORDER BY tu.offered_at DESC
        """,
    ).param("t", terminalId).query { rs, _ ->
        UpdateRow(
            rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
            rs.getObject(5) as Int?, rs.getString(6),
        )
    }.list()

    fun markOffered(campaignId: Long, terminalId: Long) {
        jdbc.sql(
            """
            INSERT INTO terminal_update (campaign_id, terminal_id, state, offered_at, updated_at)
            VALUES (:c, :t, 'OFFERED', now(), now())
            ON CONFLICT (campaign_id, terminal_id) DO NOTHING
            """,
        ).param("c", campaignId).param("t", terminalId).update()
    }

    fun markDownloaded(campaignId: Long, terminalId: Long) {
        jdbc.sql(
            """
            UPDATE terminal_update SET state = 'DOWNLOADED', downloaded_at = now(), updated_at = now()
            WHERE campaign_id = :c AND terminal_id = :t AND state = 'OFFERED'
            """,
        ).param("c", campaignId).param("t", terminalId).update()
    }

    fun setResult(campaignId: Long, terminalId: Long, state: String, upDuration: Int?, description: String?) {
        jdbc.sql(
            """
            UPDATE terminal_update
            SET state = :s, up_duration = :d, description = :desc, finished_at = now(), updated_at = now(),
                downloaded_at = COALESCE(downloaded_at, now())
            WHERE campaign_id = :c AND terminal_id = :t
            """,
        )
            .param("s", state)
            .param("d", upDuration, Types.INTEGER)
            .param("desc", description, Types.VARCHAR)
            .param("c", campaignId)
            .param("t", terminalId)
            .update()
    }
}

/** Кой файл да се предложи на терминала – обща логика за checkVer, saveHB (UAY) и по-късно за Web. */
@Service
class OfferService(private val campaigns: CampaignRepository) {

    fun offersFor(t: TerminalContext, versions: ReportedVersions): List<Offer> {
        val finished = campaigns.updatesFor(t.id)
            .filter { it.state == "FAIL" }
            .map { it.campaignId }
            .toSet()
        return campaigns.active()
            .asSequence()
            .filter { it.id !in finished }            // след FAIL не предлагаме отново (без цикъл); нов опит = нова кампания
            .filter { it.target.matches(t) }
            // Development файл – само за Development терминал.
            .filter { it.file.environment == "PRODUCTION" || t.environment == "DEVELOPMENT" }
            // Файл само за определени модели (напр. фърмуер) – никога на друг модел.
            .filter { it.file.fitsModel(t.model) }
            .filter { Versions.isNewer(it.file.version, versions.forApp(it.file.appIdentifier)) }
            .distinctBy { it.file.appIdentifier }      // по един файл на тип – от най-новата кампания
            .map { Offer(it.id, it.file, it.priority) }
            .sortedBy { it.priority }                  // редът на инсталиране
            .toList()
    }
}
