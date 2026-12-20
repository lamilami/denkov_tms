package bg.datecs.tms.crypto

import bg.datecs.tms.config.TmsProperties
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM за процесорни тайни и TOTP тайни.
 * Формат: [версия=1][IV 12 байта][шифротекст + таг 16 байта].
 * Главният ключ е извън базата: файл (Docker secret) или променлива на средата.
 */
@Component
class SecretCipher(props: TmsProperties) {
    private val key: SecretKeySpec
    private val random = SecureRandom()

    init {
        val encoded = when {
            props.crypto.masterKeyFile.isNotBlank() -> Files.readString(Path.of(props.crypto.masterKeyFile)).trim()
            props.crypto.masterKey.isNotBlank() -> props.crypto.masterKey.trim()
            else -> error("TMS master key is not configured: set tms.crypto.master-key-file (TMS_MASTER_KEY_FILE) or TMS_MASTER_KEY")
        }
        val bytes = Base64.getDecoder().decode(encoded)
        require(bytes.size == 32) { "TMS master key must be 32 bytes (base64), got ${bytes.size}" }
        key = SecretKeySpec(bytes, "AES")
    }

    fun encrypt(plain: String): ByteArray {
        val iv = ByteArray(IV_LEN).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return byteArrayOf(VERSION) + iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
    }

    fun decrypt(blob: ByteArray): String {
        require(blob.size > 1 + IV_LEN && blob[0] == VERSION) { "Unsupported secret format" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, blob, 1, IV_LEN))
        return String(cipher.doFinal(blob, 1 + IV_LEN, blob.size - 1 - IV_LEN), Charsets.UTF_8)
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val VERSION: Byte = 1
        const val IV_LEN = 12
        const val TAG_BITS = 128
    }
}
