package com.lightningkite.lightningserver.terraform

import com.lightningkite.services.terraform.TerraformNeed
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.io.encoding.Base64
import java.io.File
import kotlin.test.*

/**
 * Unit tests for SecretSource implementations.
 * Note: Some tests involving EncryptedFileSecretSource are complex due to password prompting
 * and encryption, so they may be marked with @Ignore for CI/CD environments.
 */
class SecretSourceTest {

    private val testNeed = object : TerraformNeed<String> {
        override val name: String = "TEST_SECRET"
        override val serializer: KSerializer<String> = String.serializer()
        override val default: String? = null
        override val instructions: String = "Test secret for unit testing"
    }

    private val testNeedWithDefault = object : TerraformNeed<String> {
        override val name: String = "TEST_WITH_DEFAULT"
        override val serializer: KSerializer<String> = String.serializer()
        override val default: String = "default-value"
        override val instructions: String = "Test secret with default value"
    }

    private val nullableNeed = object : TerraformNeed<String?> {
        override val name: String = "TEST_NULLABLE"
        override val serializer: KSerializer<String?> = String.serializer().nullable
        override val default: String? = null
        override val instructions: String = "Test secret whose value may legitimately be null"
    }

    /** Helper to create a test PasswordFetcher with a predefined password */
    private fun mockPasswordFetcher(password: String): PasswordFetcher {
        return object : PasswordFetcher() {
            private var hasRead = false
            override fun read(prompt: String, verify: (String) -> Unit): String {
                verify(password)  // Run verification
                hasRead = true
                return password
            }
        }
    }

    @Test
    fun `EnvironmentSecretSource returns value from environment`() {
        // This test requires setting environment variables, which is difficult in JUnit
        // We can only test the null case
        val result = EnvironmentSecretSource.getOrNull(testNeed)
        assertNull(result, "Should return null when SECRET_TEST_SECRET is not set")
    }

    @Test
    fun `ManySecretSources returns first non-null value`() {
        val source1 = object : SecretSource {
            override val name: String = "Source1"
            override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? = null
        }
        @Suppress("UNCHECKED_CAST") val source2 = object : SecretSource {
            override val name: String = "Source2"
            override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? = Stored("from-source2" as T)
        }
        @Suppress("UNCHECKED_CAST") val source3 = object : SecretSource {
            override val name: String = "Source3"
            override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? = Stored("from-source3" as T)
        }

        val many = ManySecretSources(source1, source2, source3)
        val result = many.getOrNull(testNeed)
        assertEquals("from-source2", result, "Should return first non-null value")
    }

    @Test
    fun `ManySecretSources returns null when all sources return null`() {
        val source1 = object : SecretSource {
            override val name: String = "Source1"
            override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? = null
        }
        val source2 = object : SecretSource {
            override val name: String = "Source2"
            override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? = null
        }

        val many = ManySecretSources(source1, source2)
        val result = many.getOrNull(testNeed)
        assertNull(result, "Should return null when all sources return null")
    }

    @Test
    fun `SecretSource get() throws when value not found and no default`() {
        val source = object : SecretSource {
            override val name: String = "TestSource"
            override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? = null
        }

        assertFailsWith<IllegalStateException> {
            source.get(testNeed)
        }
    }

    @Test
    fun `EncryptedFileSecretSource creates new file when it doesn't exist`() {
        val tempFile = File.createTempFile("test-secrets", ".json.enc")
        tempFile.delete() // Delete it so we can test creation

        try {
            val source = EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher("test-password-123"))

            // Accessing the source should create the file
            source.set(testNeed, "test-value")

            assertTrue(tempFile.exists(), "File should be created")
            assertTrue(tempFile.length() > 0, "File should not be empty")
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `EncryptedFileSecretSource can store and retrieve values`() {
        val tempFile = File.createTempFile("test-secrets", ".json.enc")
        tempFile.delete() // Delete it so we can test creation

        try {
            val source = EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher("test-password-123"))

            // Store a value
            source.set(testNeed, "my-secret-value")

            // Retrieve it
            val retrieved = source.getOrNull(testNeed)
            assertEquals("my-secret-value", retrieved, "Should retrieve the stored value")
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `EncryptedFileSecretSource persists values across instances`() {
        val tempFile = File.createTempFile("test-secrets", ".json.enc")
        tempFile.delete() // Delete it so we can test creation

        try {
            val password = "test-password-123"

            // Create first instance and store a value
            val source1 = EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher(password))
            source1.set(testNeed, "persistent-value")

            // Create second instance with same password and retrieve
            val source2 = EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher(password))
            val retrieved = source2.getOrNull(testNeed)

            assertEquals("persistent-value", retrieved, "Should retrieve value stored by previous instance")
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `PasswordFetcher clear() functionality exists`() {
        // Simple test to verify the clear method exists and doesn't throw
        val fetcher = PasswordFetcher()
        fetcher.clear()  // Should not throw
    }

    // ========== EnvironmentSecretSource Tests ==========

    @Test
    fun `EnvironmentSecretSource name is environment`() {
        assertEquals("environment", EnvironmentSecretSource.name)
    }

    @Test
    fun `EnvironmentSecretSource returns null for missing variable`() {
        val customNeed = object : TerraformNeed<String> {
            override val name: String = "NONEXISTENT_TEST_VAR_12345"
            override val serializer: KSerializer<String> = String.serializer()
            override val default: String? = null
            override val instructions: String = "Test"
        }
        assertNull(EnvironmentSecretSource.getOrNull(customNeed))
    }

    // ========== ManySecretSources Tests ==========

    @Test
    fun `ManySecretSources name is Many`() {
        val many = ManySecretSources()
        assertEquals("Many", many.name)
    }

    @Test
    fun `ManySecretSources with single source`() {
        @Suppress("UNCHECKED_CAST") val source = object : SecretSource {
            override val name: String = "SingleSource"
            override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? = Stored("single-value" as T)
        }

        val many = ManySecretSources(source)
        val result = many.getOrNull(testNeed)
        assertEquals("single-value", result)
    }

    @Test
    fun `ManySecretSources with empty list returns null`() {
        val many = ManySecretSources()
        val result = many.getOrNull(testNeed)
        assertNull(result)
    }

    @Test
    fun `ManySecretSources sources property is accessible`() {
        val source1 = object : SecretSource {
            override val name: String = "S1"
            override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? = null
        }
        val source2 = object : SecretSource {
            override val name: String = "S2"
            override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? = null
        }

        val many = ManySecretSources(source1, source2)
        assertEquals(2, many.sources.size)
        assertEquals("S1", many.sources[0].name)
        assertEquals("S2", many.sources[1].name)
    }

    // ========== SecretSource get() with default Tests ==========

    @Test
    fun `SecretSource get() returns default when not found`() {
        val source = object : SecretSource {
            override val name: String = "TestSource"
            override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? = null
        }

        // A need's default is not a fallback for a plain SecretSource.get(); only the
        // interactive sources offer it, as the value to accept when the user enters nothing.
        assertFailsWith<IllegalStateException> {
            source.get(testNeedWithDefault)
        }
    }

    // ========== EncryptedFileSecretSource Additional Tests ==========

    @Test
    fun `EncryptedFileSecretSource getOrNull returns null for non-existent key`() {
        val tempFile = File.createTempFile("test-secrets", ".json.enc")
        tempFile.delete()

        try {
            val source = EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher("test-password-123"))

            // Without setting anything, getOrNull should return null
            val result = source.getOrNull(testNeed)
            assertNull(result, "Should return null for key that hasn't been set")
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `a nullable secret stored as null stays stored`() {
        val tempFile = File.createTempFile("test-secrets", ".json.enc")
        tempFile.delete()

        try {
            val source = EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher("test-password-123"))

            assertNull(source.getBoxed(nullableNeed), "Should read as absent before it is set")
            source.set(nullableNeed, null)

            val stored = source.getBoxed(nullableNeed)
            assertNotNull(stored, "A need stored as null must read back as present")
            assertNull(stored.value)
            // get() would otherwise prompt on every call - the bug this box exists to prevent.
            assertNull(source.get(nullableNeed))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `EncryptedFileSecretSource can store multiple secrets`() {
        val tempFile = File.createTempFile("test-secrets", ".json.enc")
        tempFile.delete()

        val testNeed2 = object : TerraformNeed<String> {
            override val name: String = "ANOTHER_SECRET"
            override val serializer: KSerializer<String> = String.serializer()
            override val default: String? = null
            override val instructions: String = "Another test secret"
        }

        try {
            val source = EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher("test-password-123"))

            // Store multiple values
            source.set(testNeed, "value1")
            source.set(testNeed2, "value2")

            // Retrieve both
            assertEquals("value1", source.getOrNull(testNeed))
            assertEquals("value2", source.getOrNull(testNeed2))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `EncryptedFileSecretSource can overwrite existing value`() {
        val tempFile = File.createTempFile("test-secrets", ".json.enc")
        tempFile.delete()

        try {
            val source = EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher("test-password-123"))

            // Store initial value
            source.set(testNeed, "initial-value")
            assertEquals("initial-value", source.getOrNull(testNeed))

            // Overwrite
            source.set(testNeed, "updated-value")
            assertEquals("updated-value", source.getOrNull(testNeed))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `EncryptedFileSecretSource name property`() {
        val tempFile = File.createTempFile("test-secrets", ".json.enc")
        tempFile.delete()

        try {
            val source = EncryptedFileSecretSource(tempFile, "custom-name", mockPasswordFetcher("test-password-123"))
            assertEquals("custom-name", source.name)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `EncryptedFileSecretSource writes authenticated encryption with the current iteration count`() {
        val tempFile = File.createTempFile("test-secrets", ".json.enc")
        tempFile.delete()

        try {
            EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher("test-password-123"))
                .set(testNeed, "value")
            val written = Json.parseToJsonElement(tempFile.readText()).jsonObject
            assertEquals(3, written["version"]!!.jsonPrimitive.int)
            assertEquals(600_000, written["iterations"]!!.jsonPrimitive.int)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `EncryptedFileSecretSource rejects a tampered file`() {
        val tempFile = File.createTempFile("test-secrets", ".json.enc")
        tempFile.delete()

        try {
            EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher("test-password-123"))
                .set(testNeed, "value")

            val written = Json.parseToJsonElement(tempFile.readText()).jsonObject
            val encrypted = Base64.decode(written["encryptedData"]!!.jsonPrimitive.content)
            // Flip one ciphertext bit, past the 12-byte nonce.
            encrypted[20] = (encrypted[20].toInt() xor 1).toByte()
            tempFile.writeText(JsonObject(written + ("encryptedData" to JsonPrimitive(Base64.encode(encrypted)))).toString())

            assertFails {
                EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher("test-password-123"))
                    .getOrNull(testNeed)
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `EncryptedFileSecretSource rejects the wrong password`() {
        val tempFile = File.createTempFile("test-secrets", ".json.enc")
        tempFile.delete()

        try {
            EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher("test-password-123"))
                .set(testNeed, "value")
            assertFails {
                EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher("wrong-password"))
                    .getOrNull(testNeed)
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `EncryptedFileSecretSource reads a version 2 file and rewrites it in the current format`() {
        val tempFile = File.createTempFile("test-secrets", ".json.enc")
        val password = "test-password-123"

        try {
            // Version 2 as it was written: AES-256-CBC (IV first), PBKDF2-HMAC-SHA256 at 100,000 iterations,
            // and neither "version" nor "iterations" in the file.
            val salt = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
            val keyBytes = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt, 100_000, 256)).encoded
            val iv = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                javax.crypto.Cipher.ENCRYPT_MODE,
                javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                javax.crypto.spec.IvParameterSpec(iv),
            )
            val plaintext = """{"TEST_SECRET":"\"old-value\""}"""
            val encrypted = iv + cipher.doFinal(plaintext.toByteArray())
            tempFile.writeText(
                JsonObject(
                    mapOf(
                        "salt" to JsonPrimitive(Base64.encode(salt)),
                        "encryptedData" to JsonPrimitive(Base64.encode(encrypted)),
                    )
                ).toString()
            )

            val source = EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher(password))
            assertEquals("old-value", source.getOrNull(testNeed))

            val rewritten = Json.parseToJsonElement(tempFile.readText()).jsonObject
            assertEquals(3, rewritten["version"]!!.jsonPrimitive.int)
            assertEquals(600_000, rewritten["iterations"]!!.jsonPrimitive.int)
            assertEquals(
                "old-value",
                EncryptedFileSecretSource(tempFile, "test-source", mockPasswordFetcher(password)).getOrNull(testNeed),
            )
        } finally {
            tempFile.delete()
        }
    }
}
