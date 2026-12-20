package bg.datecs.tms.pos

import bg.datecs.tms.applock.AppLockService
import bg.datecs.tms.common.Json
import bg.datecs.tms.update.DownloadService
import bg.datecs.tms.update.PackageStorage
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.info.BuildProperties
import org.springframework.core.io.FileSystemResource
import org.springframework.core.io.Resource
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpRange
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import java.nio.file.Files
import java.time.OffsetDateTime
import java.time.ZoneOffset

class BadPosRequest(message: String) : RuntimeException(message)
class TooManyRequests : RuntimeException("Too many requests")

/**
 * TMS POS API V1.5 – същите пътища, имена на полета и retCode стойности, които BlueServ 17.x ползва.
 * Пътят на API-то ({apiPath}) е настройка; останалите са твърдо в BlueServ под /sxtms/online/tms.
 * Телата се четат като текст и се разбират толерантно (Content-Type от терминала не е гарантиран).
 */
@RestController
class PosController(
    private val checkVer: CheckVerService,
    private val heartbeat: HeartbeatService,
    private val upResult: UpResultService,
    private val registration: RegistrationService,
    private val zenData: ZenDataService,
    private val appLock: AppLockService,
    private val downloads: DownloadService,
    private val storage: PackageStorage,
    private val limiter: RateLimiter,
    private val build: ObjectProvider<BuildProperties>,
) {
    @GetMapping("$BASE/serverstatus")
    fun serverStatus(): Map<String, Any?> = ordered(
        // TODO(V1.5): точният формат на отговора.
        "retCode" to RetCode.SUCC.name,
        "retMsg" to "Success",
        "status" to "UP",
        "serverTime" to OffsetDateTime.now(ZoneOffset.UTC).toString(),
        "version" to build.ifAvailable?.version,
    )

    @PostMapping("$BASE/registration")
    fun registration(@RequestBody(required = false) body: String?): Map<String, Any?> =
        registration.register(parse(body))

    @PostMapping("\${tms.pos.api-path:/sxtms/online/tms/v2}/{sn}/checkVer")
    fun checkVer(
        @PathVariable sn: String,
        @RequestBody(required = false) body: String?,
        request: HttpServletRequest,
    ): Map<String, Any?> {
        limitSn(sn)
        return checkVer.checkVer(sn, parse(body), request.remoteAddr)
    }

    /** App Lock: новата парола от терминала (tms-app-lock-backend-spec.md 4.2). */
    @PostMapping("\${tms.pos.api-path:/sxtms/online/tms/v2}/{sn}/appLock")
    fun appLock(
        @PathVariable sn: String,
        @RequestBody(required = false) body: String?,
        request: HttpServletRequest,
    ): Map<String, Any?> {
        limitSn(sn)
        return appLock.setFromTerminal(sn, parse(body), request.remoteAddr)
    }

    @PostMapping("\${tms.pos.api-path:/sxtms/online/tms/v2}/saveHB", produces = ["text/plain;charset=UTF-8"])
    fun saveHeartbeat(@RequestBody(required = false) body: String?, request: HttpServletRequest): String {
        val json = parse(body)
        val sn = snFrom(json) ?: throw BadPosRequest("Missing terminal.sn")
        limitSn(sn)
        return heartbeat.save(sn, json, request.remoteAddr)
    }

    @PostMapping("$BASE/{sn}/upResult")
    fun upResult(@PathVariable sn: String, @RequestParam("message", required = false) message: String?): Map<String, Any?> {
        limitSn(sn)
        return upResult.handle(sn, message)
    }

    @PostMapping("$BASE/zenData")
    fun zenData(@RequestParam("data", required = false) data: String?): Map<String, Any?> = zenData.store(data)

    /** Сваляне с Range (206) и Content-Length – Spring MVC ги обработва за Resource. */
    @GetMapping("${DownloadService.DOWNLOAD_PREFIX}/{token}/{fileName}")
    fun download(
        @PathVariable token: String,
        @PathVariable fileName: String,
        @RequestHeader(HttpHeaders.RANGE, required = false) range: String?,
    ): ResponseEntity<Resource> {
        val target = downloads.resolve(token) ?: return ResponseEntity.notFound().build()
        val path = storage.resolve(target.file.storagePath)
        if (!Files.isRegularFile(path)) return ResponseEntity.status(HttpStatus.GONE).build()

        val size = target.file.size
        val complete = if (range.isNullOrBlank()) true else runCatching {
            HttpRange.parseRanges(range).any { it.getRangeEnd(size) >= size - 1 }
        }.getOrDefault(false)
        downloads.markServed(target, complete)

        return ResponseEntity.ok()
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(target.file.downloadName).build().toString())
            .header(HttpHeaders.ETAG, "\"${target.file.md5}\"")
            .body(FileSystemResource(path))
    }

    private fun limitSn(sn: String) {
        if (!limiter.allowSn(sn)) throw TooManyRequests()
    }

    private fun parse(body: String?) = Json.parseOrNull(body) ?: throw BadPosRequest("Invalid JSON")

    companion object {
        const val BASE = "/sxtms/online/tms"
    }
}

@RestControllerAdvice(assignableTypes = [PosController::class])
class PosErrorHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(BadPosRequest::class)
    fun bad(e: BadPosRequest): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(retOnly(RetCode.FAIL, e.message ?: "Bad request"))

    @ExceptionHandler(TooManyRequests::class)
    fun tooMany(e: TooManyRequests): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).contentType(MediaType.APPLICATION_JSON).body(retOnly(RetCode.FAIL, "Too many requests"))

    @ExceptionHandler(Exception::class)
    fun unexpected(e: Exception): ResponseEntity<Map<String, Any?>> {
        log.error("POS API error", e)
        return ResponseEntity.internalServerError().contentType(MediaType.APPLICATION_JSON).body(retOnly(RetCode.FAIL, "Server error"))
    }
}
