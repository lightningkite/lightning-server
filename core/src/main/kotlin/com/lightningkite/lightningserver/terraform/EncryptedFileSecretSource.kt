package com.lightningkite.lightningserver.terraform

import com.lightningkite.services.terraform.TerraformNeed
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.swing.JOptionPane
import kotlin.io.encoding.Base64

/**
 * Helper class for prompting and caching password input.
 * Once a password is entered, it's cached in memory for the session to avoid repeated prompts.
 *
 * **Security Note**: The password is stored in plain text in memory. Call [clear] to remove it.
 */
public open class PasswordFetcher() {
    private var present: String? = null

    /** Clears the cached password, forcing a re-prompt on next [read] call. */
    public fun clear() {
        present = null
    }

    /**
     * Prompts for a password, with optional verification.
     * If a password was previously entered, returns the cached value.
     *
     * Uses System.console() for hidden input if available, otherwise falls back to GUI prompt.
     *
     * @param prompt The message to display when prompting for password
     * @param verify Function to validate the password (e.g., by attempting decryption)
     * @return The validated password
     */
    public open fun read(prompt: String, verify: (String) -> Unit): String {
        return present ?: run {
            while (true) {
                println(prompt)
                val password =
                    System.console()?.readPassword()?.toString() ?: JOptionPane.showInputDialog(null, prompt, "")
                if (password == null) {
                    throw IllegalStateException("No Input Provided")
                }
                try {
                    verify(password)
                    present = password
                    break
                } catch (e: Exception) {
                    println("Invalid password: ${e.message}.  Try again:")
                }
            }
            present!!
        }
    }
}

// The defaults are what version 2 files hold: they were written without these two fields.
@Serializable
private data class EncryptedFileFormat(
    val version: Int = 2,
    val salt: String,
    val iterations: Int = 100_000,
    val encryptedData: String,
)

private const val currentVersion = 3

// OWASP's minimum for PBKDF2-HMAC-SHA256.  The password is typed by a person, so the count matters.
private const val currentIterations = 600_000

/**
 * A [PopulatableSecretSource] that stores secrets in an encrypted JSON file.
 * Secrets are encrypted using AES-256-GCM with a key derived from a password via PBKDF2-HMAC-SHA256.
 *
 * Creates ~/.lightningserver/{name}.json.enc if no file is specified.
 *
 * **File Format** (JSON):
 * ```json
 * {
 *   "version": 3,
 *   "salt": "<base64-encoded-salt>",
 *   "iterations": 600000,
 *   "encryptedData": "<base64-encoded-encrypted-json>"
 * }
 * ```
 *
 * **Security Notes**:
 * - This implementation provides strong encryption suitable for local development and testing
 * - For production deployments, consider using a dedicated secret manager (AWS Secrets Manager, HashiCorp Vault, etc.)
 * - The encrypted file should still be protected with filesystem permissions
 * - Password strength is critical - use a strong, unique password
 *
 * **Older files** are read, then rewritten in the current format:
 * - Version 3 with fewer iterations than the current count
 * - Version 2: AES-256-CBC, PBKDF2 with salt
 * - Version 1: AES-256-CBC, SHA-256 of the password without salt, no JSON wrapper
 *
 * @param file The file to store encrypted secrets in
 * @param name Display name for this secret source
 * @param passwordFetcher Helper for password prompting and caching
 */
public class EncryptedFileSecretSource(
    private val file: File,
    override val name: String = file.toString(),
    private val passwordFetcher: PasswordFetcher = PasswordFetcher(),
) : PopulatableSecretSource {

    /**
     * Convenience constructor that creates a file at ~/.lightningserver/{name}.json.enc
     *
     * @param name Name for the secrets file (e.g., "production", "staging")
     */
    public constructor(name: String, passwordFetcher: PasswordFetcher = PasswordFetcher()) : this(
        File(System.getProperty("user.home"), ".lightningserver/$name.json.enc"),
        "~/.lightningserver/$name.json.enc",
        passwordFetcher
    )

    private val json = Json
    private val gcm = CryptographyProvider.Default.get(AES.GCM)
    private val cbc = CryptographyProvider.Default.get(AES.CBC)
    private var password: String? = null
    private var map: HashMap<String, String>? = null

    private fun pbkdf2(password: String, salt: ByteArray, iterations: Int): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password.toCharArray(), salt, iterations, 256))
            .encoded

    /** Throws if the password is wrong.  [format] is null for a version 1 file, which is [bytes] with no wrapper. */
    private fun decrypt(password: String, format: EncryptedFileFormat?, bytes: ByteArray): String {
        if (format == null) {
            val keyBytes = CryptographyProvider.Default.get(SHA256).hasher().hashBlocking(password.toByteArray())
            val key = cbc.keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, keyBytes)
            return key.cipher().decryptBlocking(bytes).decodeToString()
        }
        val keyBytes = pbkdf2(password, Base64.decode(format.salt), format.iterations)
        val encrypted = Base64.decode(format.encryptedData)
        return when (format.version) {
            2 -> cbc.keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, keyBytes)
                .cipher().decryptBlocking(encrypted).decodeToString()

            3 -> gcm.keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, keyBytes)
                .cipher().decryptBlocking(encrypted).decodeToString()

            else -> throw IllegalStateException("$name has unknown secrets file version ${format.version}")
        }
    }

    private fun getMap(): MutableMap<String, String> {
        map?.let { return it }
        if (!file.exists()) {
            password = passwordFetcher.read("Pick your secrets password for $name:") { /* no verification needed */ }
            val newMap = HashMap<String, String>()
            map = newMap
            file.parentFile?.mkdirs()
            saveEncrypted()
            return newMap
        }

        val bytes = file.readBytes()
        val format = try {
            json.decodeFromString<EncryptedFileFormat>(bytes.decodeToString())
        } catch (e: SerializationException) {
            null
        }
        val password = passwordFetcher.read("Enter your secrets password for $name:") { decrypt(it, format, bytes) }
        this.password = password
        val loaded = json.decodeFromString<HashMap<String, String>>(decrypt(password, format, bytes))
        map = loaded
        if (format == null || format.version < currentVersion || format.iterations < currentIterations) {
            println("Note: Rewriting secrets file $name in the current format")
            saveEncrypted()
        }
        return loaded
    }

    private fun saveEncrypted() {
        val salt = CryptographyRandom.nextBytes(32)
        val key = gcm.keyDecoder()
            .decodeFromByteArrayBlocking(AES.Key.Format.RAW, pbkdf2(password!!, salt, currentIterations))
        val format = EncryptedFileFormat(
            version = currentVersion,
            salt = Base64.encode(salt),
            iterations = currentIterations,
            encryptedData = Base64.encode(key.cipher().encryptBlocking(json.encodeToString(map).toByteArray()))
        )
        file.writeText(json.encodeToString(format))
    }

    override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? {
        return getMap()[need.name]?.let { Stored(json.decodeFromString(need.serializer, it)) }
    }

    override fun <T> set(need: TerraformNeed<T>, value: T) {
        getMap()[need.name] = json.encodeToString(need.serializer, value)
        saveEncrypted()
    }
}
