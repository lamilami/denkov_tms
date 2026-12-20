package bg.datecs.tms.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("tms")
data class TmsProperties(
    val pos: Pos = Pos(),
    val storage: Storage = Storage(),
    val crypto: Crypto = Crypto(),
    val heartbeat: Heartbeat = Heartbeat(),
    val appLock: AppLock = AppLock(),
    val web: Web = Web(),
) {
    data class Pos(
        val apiPath: String = "/sxtms/online/tms/v2",
        val authorization: String = "",
        val publicBaseUrl: String = "https://tms.datecs.local",
        val rateLimitPerSnPerMinute: Int = 60,
        val rateLimitPerIpPerMinute: Int = 600,
        val downloadTokenTtl: Duration = Duration.ofHours(24),
        val logRequests: Boolean = false,
    )

    data class Storage(val dir: String = "./data/files")

    data class Crypto(val masterKeyFile: String = "", val masterKey: String = "")

    data class Heartbeat(val defaultIntervalMin: Int = 15, val retentionDays: Int = 90)

    /** App Lock: срок на временната парола и допустими PBKDF2 итерации от терминала. */
    data class AppLock(
        val tempPasswordTtl: Duration = Duration.ofHours(72),
        val minIterations: Int = 100_000,
        val maxIterations: Int = 10_000_000,
    )

    /** Web вход (заданието, "Сигурност"). */
    data class Web(
        val maxFailedLogins: Int = 5,
        val lockout: Duration = Duration.ofMinutes(15),
        val minPasswordLength: Int = 10,
        val totpIssuer: String = "TMS BlueServ",
    )
}
