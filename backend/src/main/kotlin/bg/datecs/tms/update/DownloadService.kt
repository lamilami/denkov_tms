package bg.datecs.tms.update

import bg.datecs.tms.config.TmsProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.SecureRandom
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Base64

data class DownloadTarget(
    val token: String,
    val terminalId: Long,
    val campaignId: Long?,
    val file: PackageInfo,
)

/**
 * appDownURL: пълен HTTPS адрес към същия сървър с токен, издаден за (терминал, файл) и валиден 24 часа.
 * Токенът се преизползва в рамките на валидността си, за да работи възобновяване с Range.
 */
@Service
class DownloadService(
    private val jdbc: JdbcClient,
    private val props: TmsProperties,
    private val campaigns: CampaignRepository,
) {
    private val random = SecureRandom()

    fun urlFor(terminalId: Long, offer: Offer): String {
        val token = findReusable(terminalId, offer.file.id) ?: create(terminalId, offer)
        return "${props.pos.publicBaseUrl.trimEnd('/')}$DOWNLOAD_PREFIX/$token/${offer.file.downloadName}"
    }

    fun resolve(token: String): DownloadTarget? = jdbc.sql(
        """
        SELECT d.token, d.terminal_id, d.campaign_id,
               f.id, f.app_identifier, f.version, f.size, f.md5, f.storage_path, f.original_name
        FROM download_token d JOIN package_file f ON f.id = d.package_file_id
        WHERE d.token = :tok AND d.expires_at > now() AND f.status <> 'DRAFT'
        """,
    ).param("tok", token).query { rs, _ ->
        DownloadTarget(
            token = rs.getString("token"),
            terminalId = rs.getLong("terminal_id"),
            campaignId = rs.getObject("campaign_id") as Long?,
            file = PackageInfo(
                rs.getLong("id"), rs.getString("app_identifier"), rs.getString("version"), rs.getLong("size"),
                rs.getString("md5"), rs.getString("storage_path"), rs.getString("original_name"),
            ),
        )
    }.optional().orElse(null)

    /** complete = заявката стига до последния байт на файла. */
    @Transactional
    fun markServed(target: DownloadTarget, complete: Boolean) {
        jdbc.sql(
            """
            UPDATE download_token
            SET first_used_at = COALESCE(first_used_at, now()),
                completed_at = CASE WHEN :c THEN COALESCE(completed_at, now()) ELSE completed_at END
            WHERE token = :tok
            """,
        ).param("c", complete).param("tok", target.token).update()
        if (complete && target.campaignId != null) campaigns.markDownloaded(target.campaignId, target.terminalId)
    }

    private fun findReusable(terminalId: Long, fileId: Long): String? = jdbc.sql(
        """
        SELECT token FROM download_token
        WHERE terminal_id = :t AND package_file_id = :f AND expires_at > now() + interval '1 hour'
        ORDER BY expires_at DESC LIMIT 1
        """,
    ).param("t", terminalId).param("f", fileId).query(String::class.java).optional().orElse(null)

    private fun create(terminalId: Long, offer: Offer): String {
        val bytes = ByteArray(24).also(random::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        jdbc.sql(
            """
            INSERT INTO download_token (token, terminal_id, package_file_id, campaign_id, expires_at)
            VALUES (:tok, :t, :f, :c, :exp)
            """,
        )
            .param("tok", token).param("t", terminalId).param("f", offer.file.id)
            .param("c", offer.campaignId, Types.BIGINT)
            .param("exp", OffsetDateTime.now(ZoneOffset.UTC).plus(props.pos.downloadTokenTtl), Types.TIMESTAMP_WITH_TIMEZONE)
            .update()
        return token
    }

    companion object {
        const val DOWNLOAD_PREFIX = "/sxtms/online/tms/download"
    }
}
