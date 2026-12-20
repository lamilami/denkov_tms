package bg.datecs.tms.update

import bg.datecs.tms.config.TmsProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.sql.Types
import java.util.HexFormat

val APP_IDENTIFIERS = setOf("APK", "FR", "PINPAD", "CEMV", "CLEMV", "CPAKEY", "CLAKEY")

/**
 * Файлове за разпространение (F3). Съдържанието се пази като <dir>/<APP>/<sha256>; след публикуване е неизменяемо.
 * Етап 1: качване от скрипт (SeedRunner). Етап 2: качване от Web.
 */
@Service
class PackageStorage(private val jdbc: JdbcClient, props: TmsProperties) {
    private val root: Path = Path.of(props.storage.dir).toAbsolutePath().normalize()

    fun resolve(storagePath: String): Path {
        val p = root.resolve(storagePath).normalize()
        require(p.startsWith(root)) { "Invalid storage path" }
        return p
    }

    /**
     * Регистрира файл. Ако (appIdentifier, version) вече съществува със същото съдържание – връща го;
     * с различно съдържание – грешка (файлът е неизменяем).
     */
    fun register(
        source: Path,
        appIdentifier: String,
        version: String,
        notes: String?,
        publish: Boolean,
        environment: String = "PRODUCTION",
        models: List<String> = emptyList(),
        originalName: String? = null,
        createdBy: Long? = null,
    ): Long {
        val app = appIdentifier.uppercase()
        require(app in APP_IDENTIFIERS) { "Unknown appIdentifier $appIdentifier" }
        require(Files.isRegularFile(source)) { "File not found: $source" }

        val (md5, sha256) = digests(source)
        val size = Files.size(source)

        val existing = jdbc.sql("SELECT id, sha256, status FROM package_file WHERE app_identifier = :a AND version = :v")
            .param("a", app).param("v", version)
            .query { rs, _ -> Triple(rs.getLong(1), rs.getString(2), rs.getString(3)) }
            .optional().orElse(null)
        if (existing != null) {
            check(existing.second == sha256) { "$app $version already exists with different content (files are immutable)" }
            if (publish && existing.third == "DRAFT") publish(existing.first)
            return existing.first
        }

        val relative = "$app/$sha256"
        val target = resolve(relative)
        Files.createDirectories(target.parent)
        if (!Files.exists(target)) {
            val tmp = Files.createTempFile(target.parent, "upload", ".tmp")
            Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING)
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE)
        }

        val id = jdbc.sql(
            """
            INSERT INTO package_file (app_identifier, version, size, md5, sha256, storage_path, original_name, status, notes,
                                      published_at, environment, models, created_by)
            VALUES (:a, :v, :size, :md5, :sha, :path, :name, :status, :notes, CASE WHEN :pub THEN now() END,
                    :env, CAST(:models AS jsonb), :by)
            RETURNING id
            """,
        )
            .param("a", app).param("v", version).param("size", size)
            .param("md5", md5).param("sha", sha256).param("path", relative)
            .param("name", originalName ?: source.fileName.toString())
            .param("status", if (publish) "PUBLISHED" else "DRAFT")
            .param("notes", notes, Types.VARCHAR)
            .param("pub", publish)
            .param("env", environment)
            .param("models", bg.datecs.tms.common.Json.write(models))
            .param("by", createdBy, Types.BIGINT)
            .query(Long::class.java).single()
        return id
    }

    fun publish(id: Long) {
        jdbc.sql("UPDATE package_file SET status = 'PUBLISHED', published_at = now() WHERE id = :id AND status = 'DRAFT'")
            .param("id", id).update()
    }

    private fun digests(file: Path): Pair<String, String> {
        val md5 = MessageDigest.getInstance("MD5")
        val sha = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md5.update(buf, 0, n)
                sha.update(buf, 0, n)
            }
        }
        val hex = HexFormat.of()
        return hex.formatHex(md5.digest()) to hex.formatHex(sha.digest())
    }
}
