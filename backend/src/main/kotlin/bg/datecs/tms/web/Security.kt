package bg.datecs.tms.web

import com.fasterxml.jackson.annotation.JsonInclude
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.HttpStatusEntryPoint
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter
import org.springframework.security.web.context.HttpSessionSecurityContextRepository
import org.springframework.security.web.context.SecurityContextRepository
import org.springframework.security.web.csrf.CookieCsrfTokenRepository
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler
import org.springframework.security.web.csrf.CsrfTokenRequestHandler
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler
import java.util.function.Supplier
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.filter.OncePerRequestFilter
import java.io.Serializable

enum class Role { ADMIN, FILE_OPERATOR, SUPPORT, MERCHANT_MANAGER, VIEWER }

/**
 * Правата по роля (заданието, раздел "Роли"). Сървърът проверява всяка заявка – интерфейсът само скрива бутоните.
 */
enum class Permission(vararg val roles: Role) {
    USERS_MANAGE(Role.ADMIN),
    /** Организации (Datecs и дистрибутори): нова, редакция, спиране. */
    ORGANIZATIONS_MANAGE(Role.ADMIN),
    /** Каталог с модели терминали: нов, редакция (преименуване навсякъде), деактивиране, изтриване. */
    MODELS_MANAGE(Role.ADMIN),
    AUDIT_VIEW(Role.ADMIN, Role.VIEWER),
    TERMINALS_VIEW(Role.ADMIN, Role.FILE_OPERATOR, Role.SUPPORT, Role.MERCHANT_MANAGER, Role.VIEWER),
    TERMINAL_BLOCK(Role.ADMIN, Role.SUPPORT),
    APP_LOCK_TEMP_PASSWORD(Role.ADMIN, Role.SUPPORT),
    /** Последните 4 знака на процесорните тайни. Наблюдателят не ги вижда. */
    SECRETS_LAST4(Role.ADMIN, Role.SUPPORT, Role.MERCHANT_MANAGER),
    /** Нов терминал, редакция, склад/ремонт/брак, връщане в склада, извеждане от употреба. */
    TERMINALS_MANAGE(Role.ADMIN, Role.MERCHANT_MANAGER),
    /** Записване и изтриване на процесорни тайни (само запис – прочитат се само последните 4 знака). */
    SECRETS_MANAGE(Role.ADMIN, Role.MERCHANT_MANAGER),
    /** Подмяна на повредено устройство с терминал от склада. */
    TERMINAL_SWAP(Role.ADMIN, Role.SUPPORT, Role.MERCHANT_MANAGER),
    /** Файлове и кампании за обновяване – преглед (дистрибуторът вижда напредъка само на своите терминали). */
    UPDATES_VIEW(Role.ADMIN, Role.FILE_OPERATOR, Role.SUPPORT, Role.VIEWER),
    /** Качване и публикуване на файлове, кампании. */
    UPDATES_MANAGE(Role.ADMIN, Role.FILE_OPERATOR),
    /** Табло и heartbeat на парка. */
    MONITORING_VIEW(Role.ADMIN, Role.FILE_OPERATOR, Role.SUPPORT, Role.MERCHANT_MANAGER, Role.VIEWER),
    /** CSV импорт (мърчанти, терминали в склада, свързване); всеки вид проверява и своите права. */
    IMPORTS(Role.ADMIN, Role.MERCHANT_MANAGER),
    MERCHANTS_VIEW(Role.ADMIN, Role.FILE_OPERATOR, Role.SUPPORT, Role.MERCHANT_MANAGER, Role.VIEWER),
    /** Мърчанти, локации, свързване на терминали – само в своята организация (освен Администратор). */
    MERCHANTS_MANAGE(Role.ADMIN, Role.MERCHANT_MANAGER),
    PROFILES_VIEW(Role.ADMIN, Role.FILE_OPERATOR, Role.SUPPORT, Role.MERCHANT_MANAGER, Role.VIEWER),
    /** Профили на своята организация; общите шаблони – само Администратор. */
    PROFILES_MANAGE(Role.ADMIN, Role.MERCHANT_MANAGER),
    ;

    companion object {
        fun of(role: Role): List<Permission> = entries.filter { role in it.roles }
    }
}

/** Роли със задължителен TOTP (заданието, "Сигурност"). */
val TOTP_REQUIRED_ROLES = setOf(Role.ADMIN, Role.SUPPORT)

/** Роли само за служители на Datecs. */
val DATECS_ONLY_ROLES = setOf(Role.ADMIN, Role.FILE_OPERATOR)

/** Принципалът в сесията – само id; останалото се чете от базата при всяка заявка. */
data class SessionPrincipal(val userId: Long) : Serializable

/** Потребителят на текущата заявка, прочетен наново от базата. */
data class WebUser(
    val id: Long,
    val username: String,
    val role: Role,
    val organizationId: Long,
    val organizationName: String,
    val organizationType: String,
    val mustChangePassword: Boolean,
) {
    val permissions: List<Permission> get() = Permission.of(role)
    val isAdmin: Boolean get() = role == Role.ADMIN

    fun has(p: Permission) = role in p.roles

    /** null = всички организации (Администратор). */
    val organizationScope: Long? get() = if (isAdmin) null else organizationId

    fun canSee(organizationId: Long) = isAdmin || organizationId == this.organizationId
}

class ApiException(val status: HttpStatus, message: String) : RuntimeException(message)

fun badRequest(message: String) = ApiException(HttpStatus.BAD_REQUEST, message)
fun notFound(message: String = "Not found") = ApiException(HttpStatus.NOT_FOUND, message)
fun forbidden(message: String = "Forbidden") = ApiException(HttpStatus.FORBIDDEN, message)

@Component
class CurrentUser(private val jdbc: JdbcClient) {

    /** Потребителят или 401; деактивиран или изтрит потребител губи сесията веднага. */
    fun require(): WebUser {
        val principal = SecurityContextHolder.getContext().authentication?.principal as? SessionPrincipal
            ?: throw ApiException(HttpStatus.UNAUTHORIZED, "Not signed in")
        return load(principal.userId) ?: throw ApiException(HttpStatus.UNAUTHORIZED, "Not signed in")
    }

    /**
     * Потребителят с даденото право или 403. Докато не смени временната си парола,
     * потребителят може само да я смени.
     */
    fun require(permission: Permission): WebUser {
        val u = require()
        if (u.mustChangePassword) throw forbidden("Password change required")
        if (!u.has(permission)) throw forbidden()
        return u
    }

    fun load(userId: Long): WebUser? = jdbc.sql(
        """
        SELECT u.id, u.username, u.role, u.organization_id, o.name, o.type, u.must_change_password
        FROM app_user u JOIN organization o ON o.id = u.organization_id
        WHERE u.id = :id AND u.enabled AND o.enabled AND (u.locked_until IS NULL OR u.locked_until < now())
        """,
    ).param("id", userId).query { rs, _ ->
        WebUser(
            rs.getLong(1), rs.getString(2), Role.valueOf(rs.getString(3)), rs.getLong(4), rs.getString(5),
            rs.getString(6), rs.getBoolean(7),
        )
    }.optional().orElse(null)
}

/** Записва автентикацията в сесията след успешен вход (Spring Security 6 не го прави сам). */
@Component
class SessionAuth(private val repo: SecurityContextRepository) {
    fun signIn(userId: Long, request: HttpServletRequest, response: HttpServletResponse) {
        request.changeSessionId() // защита от session fixation
        val ctx = SecurityContextHolder.createEmptyContext()
        ctx.authentication = UsernamePasswordAuthenticationToken(SessionPrincipal(userId), null, emptyList())
        SecurityContextHolder.setContext(ctx)
        repo.saveContext(ctx, request, response)
    }
}

@Configuration
class WebSecurityConfig {

    @Bean
    fun passwordEncoder(): PasswordEncoder = Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()

    @Bean
    fun securityContextRepository(): SecurityContextRepository = HttpSessionSecurityContextRepository()

    /** POS API и health: без сесии и без CSRF – терминалите се проверяват от PosFilter (Authorization + SN). */
    @Bean
    @Order(1)
    fun posChain(http: HttpSecurity): SecurityFilterChain = http
        .securityMatcher("/sxtms/**", "/actuator/**")
        .authorizeHttpRequests { it.anyRequest().permitAll() }
        .csrf { it.disable() }
        .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
        .requestCache { it.disable() }
        .build()

    /** Web API: сесия в бисквитка + CSRF (XSRF-TOKEN / X-XSRF-TOKEN), 401 вместо пренасочване. */
    @Bean
    @Order(2)
    fun webChain(http: HttpSecurity, contextRepository: SecurityContextRepository): SecurityFilterChain = http
        .securityMatcher("/api/**")
        .authorizeHttpRequests {
            it.requestMatchers("/api/auth/**").permitAll()
            it.anyRequest().authenticated()
        }
        .csrf {
            it.csrfTokenRepository(
                CookieCsrfTokenRepository.withHttpOnlyFalse().apply { setCookieCustomizer { c -> c.sameSite("Strict") } },
            )
            it.csrfTokenRequestHandler(SpaCsrfTokenRequestHandler())
        }
        .addFilterAfter(CsrfCookieFilter(), BasicAuthenticationFilter::class.java)
        .securityContext { it.securityContextRepository(contextRepository) }
        .exceptionHandling { it.authenticationEntryPoint(HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)) }
        .requestCache { it.disable() }
        .formLogin { it.disable() }
        .httpBasic { it.disable() }
        .logout { it.disable() }
        .headers { h ->
            h.contentSecurityPolicy { it.policyDirectives("default-src 'none'; frame-ancestors 'none'") }
        }
        .build()

    @Bean
    @Order(3)
    fun otherChain(http: HttpSecurity): SecurityFilterChain = http
        .authorizeHttpRequests {
            it.requestMatchers("/error").permitAll()
            it.anyRequest().denyAll()
        }
        .csrf { it.disable() }
        .build()
}

/**
 * CSRF за SPA (по документацията на Spring Security): SPA-то чете бисквитката XSRF-TOKEN и я връща
 * в заглавието X-XSRF-TOKEN като обикновен текст; формулярите ползват XOR (BREACH защита).
 */
class SpaCsrfTokenRequestHandler : CsrfTokenRequestHandler {
    private val plain = CsrfTokenRequestAttributeHandler()
    private val xor = XorCsrfTokenRequestAttributeHandler()

    override fun handle(request: HttpServletRequest, response: HttpServletResponse, csrfToken: Supplier<CsrfToken>) {
        xor.handle(request, response, csrfToken)
        csrfToken.get()
    }

    override fun resolveCsrfTokenValue(request: HttpServletRequest, csrfToken: CsrfToken): String? =
        if (!request.getHeader(csrfToken.headerName).isNullOrBlank()) plain.resolveCsrfTokenValue(request, csrfToken)
        else xor.resolveCsrfTokenValue(request, csrfToken)
}

/** Зарежда CSRF токена при всяка заявка, за да стигне бисквитката XSRF-TOKEN до SPA-то. */
class CsrfCookieFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        (request.getAttribute(CsrfToken::class.java.name) as? CsrfToken)?.token
        chain.doFilter(request, response)
    }
}

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ApiError(val error: String)

@RestControllerAdvice(basePackages = ["bg.datecs.tms.web"])
class WebErrorHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(ApiException::class)
    fun api(e: ApiException) = ResponseEntity.status(e.status).body(ApiError(e.message ?: e.status.reasonPhrase))

    @ExceptionHandler(IllegalArgumentException::class)
    fun illegal(e: IllegalArgumentException) = ResponseEntity.badRequest().body(ApiError(e.message ?: "Bad request"))

    @ExceptionHandler(bg.datecs.tms.applock.AppLockDenied::class)
    fun denied(e: RuntimeException) = ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiError(e.message ?: "Forbidden"))

    @ExceptionHandler(Exception::class)
    fun unexpected(e: Exception): ResponseEntity<ApiError> {
        // Грешки на Spring MVC (невалиден JSON, липсващ параметър, грешен метод) – със своя статус.
        if (e is org.springframework.web.ErrorResponse) {
            return ResponseEntity.status(e.statusCode).body(ApiError(e.body.detail ?: "Bad request"))
        }
        if (e is org.springframework.http.converter.HttpMessageNotReadableException) {
            return ResponseEntity.badRequest().body(ApiError("Invalid request body"))
        }
        log.error("Web API error", e)
        return ResponseEntity.internalServerError().body(ApiError("Server error"))
    }
}
