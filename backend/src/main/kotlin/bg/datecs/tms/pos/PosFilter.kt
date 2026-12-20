package bg.datecs.tms.pos

import bg.datecs.tms.common.Hashing
import bg.datecs.tms.common.Json
import bg.datecs.tms.config.TmsProperties
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.ContentCachingRequestWrapper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Ограничение на заявките в минута по SN и по IP (фиксиран прозорец от 1 минута). */
@Component
class RateLimiter(private val props: TmsProperties) {
    private class Window(val minute: Long) {
        val count = AtomicInteger()
    }

    private val windows = ConcurrentHashMap<String, Window>()

    fun allowSn(sn: String) = allow("sn:$sn", props.pos.rateLimitPerSnPerMinute)

    fun allowIp(ip: String) = allow("ip:$ip", props.pos.rateLimitPerIpPerMinute)

    private fun allow(key: String, limit: Int): Boolean {
        if (limit <= 0) return true
        val minute = System.currentTimeMillis() / 60_000
        val w = windows.compute(key) { _, old -> if (old == null || old.minute != minute) Window(minute) else old }!!
        return w.count.incrementAndGet() <= limit
    }

    fun reset() = windows.clear()

    @Scheduled(fixedDelay = 300_000)
    fun cleanup() {
        val minute = System.currentTimeMillis() / 60_000
        windows.entries.removeIf { it.value.minute < minute - 1 }
    }
}

/**
 * Вход към POS API: rate limit по IP и проверка на статичния Authorization на POST заявките.
 * Authorization не идентифицира устройството – истинската проверка е SN + регистрация в базата.
 * Свалянето е защитено с токена в адреса; serverstatus е отворен (GET).
 */
@Component
class PosFilter(
    private val props: TmsProperties,
    private val limiter: RateLimiter,
) : OncePerRequestFilter() {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun shouldNotFilter(request: HttpServletRequest) = !request.requestURI.startsWith(PosController.BASE)

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (!limiter.allowIp(request.remoteAddr)) {
            reject(response, 429, "Too many requests")
            return
        }
        val expected = props.pos.authorization
        if (expected.isNotBlank() && request.method == "POST") {
            val actual = request.getHeader("Authorization")
            if (actual == null || !Hashing.constantTimeEquals(actual, expected)) {
                log.warn("POS request with invalid Authorization from {} to {}", request.remoteAddr, request.requestURI)
                reject(response, 401, "Unauthorized")
                return
            }
        }
        if (!props.pos.logRequests) {
            chain.doFilter(request, response)
            return
        }
        // Само тестова среда: пълен лог на заявката (без маскиране).
        val wrapped = ContentCachingRequestWrapper(request, 1 shl 20)
        try {
            chain.doFilter(wrapped, response)
        } finally {
            val body = String(wrapped.contentAsByteArray, Charsets.UTF_8)
            log.info("POS {} {} from {} -> {} body={} params={}", request.method, request.requestURI, request.remoteAddr,
                response.status, body, wrapped.parameterMap.mapValues { it.value.toList() })
        }
    }

    private fun reject(response: HttpServletResponse, status: Int, message: String) {
        response.status = status
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.writer.write(Json.write(retOnly(RetCode.FAIL, message)))
    }
}
