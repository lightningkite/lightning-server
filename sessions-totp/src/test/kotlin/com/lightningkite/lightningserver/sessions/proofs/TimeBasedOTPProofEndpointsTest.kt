// by Claude
package com.lightningkite.lightningserver.sessions.proofs

import com.lightningkite.lightningserver.BadRequestException
import com.lightningkite.lightningserver.auth.*
import com.lightningkite.lightningserver.definition.RuntimeDeferred
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.encryption.SecretBasis
import com.lightningkite.lightningserver.encryption.signer
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.runtime.test.TestRunner
import com.lightningkite.lightningserver.runtime.test.execute
import com.lightningkite.lightningserver.runtime.test.test
import com.lightningkite.lightningserver.serialization.registerBasicMediaTypeCoders
import com.lightningkite.lightningserver.sessions.AuthEvent
import com.lightningkite.lightningserver.sessions.AuthEventListener
import com.lightningkite.lightningserver.sessions.EstablishTotp
import com.lightningkite.lightningserver.sessions.install
import com.lightningkite.lightningserver.sessions.TotpSecret
import com.lightningkite.lightningserver.sessions.proofs.extensions.code
import com.lightningkite.lightningserver.sessions.proofs.extensions.generator
import com.lightningkite.lightningserver.typed.test
import com.lightningkite.services.cache.Cache
import com.lightningkite.services.database.Condition
import com.lightningkite.services.database.Database
import com.lightningkite.services.database.HasId
import com.lightningkite.services.database.Modification
import com.lightningkite.services.database.optics.*
import com.lightningkite.lightningserver.sessions.disabledAt
import dev.turingcomplete.kotlinonetimepassword.HmacAlgorithm
import dev.turingcomplete.kotlinonetimepassword.TimeBasedOneTimePasswordConfig
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import org.apache.commons.codec.binary.Base32
import org.junit.Test
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Tests for TimeBasedOTPProofEndpoints - TOTP-based authentication.
 */
class TimeBasedOTPProofEndpointsTest {

    @Serializable
    data class TestUser(
        override val _id: Uuid = Uuid.random(),
        val email: String = "",
    ) : HasId<Uuid> {
        companion object : PrincipalType<TestUser, Uuid> {
            override val idSerializer: KSerializer<Uuid> = Uuid.serializer()
            override val subjectSerializer: KSerializer<TestUser> = serializer()

            val users = mutableMapOf<Uuid, TestUser>()

            context(server: ServerRuntime)
            override suspend fun fetch(id: Uuid): TestUser = users[id] ?: TestUser(id)

            override fun normalizePropertyValue(property: String, value: String): String {
                return if (property == "email") value.lowercase() else value
            }

            context(server: ServerRuntime)
            override suspend fun fetchByProperty(property: String, value: String): TestUser? {
                return when (property) {
                    "email" -> users.values.find { it.email == value }
                    "TestUser/_id" -> users.values.find { it._id.toString() == value }
                    else -> super.fetchByProperty(property, value)
                }
            }
        }
    }

    private val testBasis = SecretBasis()

    // Create a known secret for testing
    private val testSecret = ByteArray(32) { (it + 1).toByte() }
    private val testSecretBase32 = Base32().encodeToString(testSecret)

    private val testConfig = TimeBasedOneTimePasswordConfig(
        timeStep = 30,
        timeStepUnit = TimeUnit.SECONDS,
        codeDigits = 6,
        hmacAlgorithm = HmacAlgorithm.SHA1
    )

    @Test
    fun `prove works with valid TOTP code`() = runBlocking {
        TestUser.users.clear()
        val userId = Uuid.random()
        val user = TestUser(userId, "test@example.com")
        TestUser.users[userId] = user

        object : ServerBuilder() {
            val database = setting("database", Database.Settings("ram"))
            val cache = setting("cache", Cache.Settings("ram"))

            init {
                registerBasicMediaTypeCoders()
                register(TestUser)
            }

            val totpEndpoints = path.path("auth").path("totp") include TimeBasedOTPProofEndpoints(
                database = database,
                cache = cache,
                proofSigner = RuntimeDeferred.Cached { testBasis.signer("proof") },
                proofExpiration = 1.hours,
                config = testConfig
            )
        }.let { server ->
            server.test({}) {
                // Insert a TOTP secret with known values
                val totpSecret = TotpSecret(
                    subjectId = TestUser.idString(userId),
                    subjectType = TestUser.name,
                    secretBase32 = testSecretBase32,
                    label = "test",
                    issuer = "TestApp",
                    period = 30.seconds,
                    digits = 6,
                    algorithm = TotpHashAlgorithm.SHA1,
                    establishedAt = Clock.System.now(),
                    lastUsedAt = Clock.System.now() // Mark as established
                )
                execute { server.totpEndpoints.modelInfo.table().insert(listOf(totpSecret)) }

                // Generate the current valid code
                val currentCode = totpSecret.code

                // Prove with the valid code
                val proof = server.totpEndpoints.prove.test(
                    null, IdentificationAndPassword(
                        type = "TestUser",
                        property = "TestUser/_id",
                        value = userId.toString(),
                        password = currentCode
                    )
                )

                assertNotNull(proof)
                assertEquals("TestUser/_id", proof.property)
                assertEquals(userId.toString(), proof.value)
                assertNotNull(proof.signature)
            }
        }
    }

    @Test
    fun `prove rejects invalid TOTP code`() = runBlocking {
        TestUser.users.clear()
        val userId = Uuid.random()
        val user = TestUser(userId, "test@example.com")
        TestUser.users[userId] = user

        object : ServerBuilder() {
            val database = setting("database", Database.Settings("ram"))
            val cache = setting("cache", Cache.Settings("ram"))

            init {
                registerBasicMediaTypeCoders()
                register(TestUser)
            }

            val totpEndpoints = path.path("auth").path("totp") include TimeBasedOTPProofEndpoints(
                database = database,
                cache = cache,
                proofSigner = RuntimeDeferred.Cached { testBasis.signer("proof") },
                proofExpiration = 1.hours,
                config = testConfig
            )
        }.let { server ->
            server.test({}) {
                // Insert a TOTP secret
                val totpSecret = TotpSecret(
                    subjectId = TestUser.idString(userId),
                    subjectType = TestUser.name,
                    secretBase32 = testSecretBase32,
                    label = "test",
                    issuer = "TestApp",
                    period = 30.seconds,
                    digits = 6,
                    algorithm = TotpHashAlgorithm.SHA1,
                    establishedAt = Clock.System.now(),
                    lastUsedAt = Clock.System.now()
                )
                execute { server.totpEndpoints.modelInfo.table().insert(listOf(totpSecret)) }

                // Try with an invalid code
                assertFailsWith<BadRequestException>("Invalid TOTP code should be rejected") {
                    server.totpEndpoints.prove.test(
                        null, IdentificationAndPassword(
                            type = "TestUser",
                            property = "TestUser/_id",
                            value = userId.toString(),
                            password = "000000"  // Likely invalid code
                        )
                    )
                }
            }
        }
    }

    @Test
    fun `prove rejects a reused TOTP code (single-use)`() = runBlocking {
        TestUser.users.clear()
        val userId = Uuid.random()
        val user = TestUser(userId, "test@example.com")
        TestUser.users[userId] = user

        object : ServerBuilder() {
            val database = setting("database", Database.Settings("ram"))
            val cache = setting("cache", Cache.Settings("ram"))

            init {
                registerBasicMediaTypeCoders()
                register(TestUser)
            }

            val totpEndpoints = path.path("auth").path("totp") include TimeBasedOTPProofEndpoints(
                database = database,
                cache = cache,
                proofSigner = RuntimeDeferred.Cached { testBasis.signer("proof") },
                proofExpiration = 1.hours,
                config = testConfig
            )
        }.let { server ->
            server.test({}) {
                val totpSecret = TotpSecret(
                    subjectId = TestUser.idString(userId),
                    subjectType = TestUser.name,
                    secretBase32 = testSecretBase32,
                    label = "test",
                    issuer = "TestApp",
                    period = 30.seconds,
                    digits = 6,
                    algorithm = TotpHashAlgorithm.SHA1,
                    establishedAt = Clock.System.now(),
                    lastUsedAt = Clock.System.now()
                )
                execute { server.totpEndpoints.modelInfo.table().insert(listOf(totpSecret)) }

                val input = IdentificationAndPassword(
                    type = "TestUser",
                    property = "TestUser/_id",
                    value = userId.toString(),
                    password = totpSecret.code
                )

                // First use of the code succeeds.
                assertNotNull(server.totpEndpoints.prove.test(null, input))

                // Replaying the same code within its time-step is rejected (single-use, RFC 6238 §5.2),
                // with the same opaque error as a wrong code.
                assertFailsWith<BadRequestException>("Reused TOTP code should be rejected") {
                    server.totpEndpoints.prove.test(null, input)
                }
            }
        }
    }

    @Test
    fun `established returns true only when lastUsedAt is set`() = runBlocking {
        TestUser.users.clear()
        val userId = Uuid.random()
        val user = TestUser(userId, "test@example.com")
        TestUser.users[userId] = user

        object : ServerBuilder() {
            val database = setting("database", Database.Settings("ram"))
            val cache = setting("cache", Cache.Settings("ram"))

            init {
                registerBasicMediaTypeCoders()
                register(TestUser)
            }

            val totpEndpoints = path.path("auth").path("totp") include TimeBasedOTPProofEndpoints(
                database = database,
                cache = cache,
                proofSigner = RuntimeDeferred.Cached { testBasis.signer("proof") },
                proofExpiration = 1.hours,
                config = testConfig
            )
        }.let { server ->
            server.test({}) {
                // Before inserting, should return false
                assertFalse(execute { server.totpEndpoints.established(TestUser, user) })

                // Insert a TOTP secret WITHOUT lastUsedAt (not yet confirmed)
                val totpSecret = TotpSecret(
                    subjectId = TestUser.idString(userId),
                    subjectType = TestUser.name,
                    secretBase32 = testSecretBase32,
                    label = "test",
                    issuer = "TestApp",
                    period = 30.seconds,
                    digits = 6,
                    algorithm = TotpHashAlgorithm.SHA1,
                    establishedAt = Clock.System.now(),
                    lastUsedAt = null // Not yet used/confirmed
                )
                execute { server.totpEndpoints.modelInfo.table().insert(listOf(totpSecret)) }

                // Should still return false because lastUsedAt is null
                assertFalse(execute { server.totpEndpoints.established(TestUser, user) })

                // After confirming (which sets lastUsedAt), should return true
                @Suppress("UNCHECKED_CAST")
                val auth = TestUser.testAuth(user) as Authentication<HasId<*>>
                server.totpEndpoints.confirm.test(auth, totpSecret.code)

                // Now should return true
                assertTrue(execute { server.totpEndpoints.established(TestUser, user) })
            }
        }
    }

    @Test
    fun `disabled TOTP secrets cannot be used`() = runBlocking {
        TestUser.users.clear()
        val userId = Uuid.random()
        val user = TestUser(userId, "test@example.com")
        TestUser.users[userId] = user

        object : ServerBuilder() {
            val database = setting("database", Database.Settings("ram"))
            val cache = setting("cache", Cache.Settings("ram"))

            init {
                registerBasicMediaTypeCoders()
                register(TestUser)
            }

            val totpEndpoints = path.path("auth").path("totp") include TimeBasedOTPProofEndpoints(
                database = database,
                cache = cache,
                proofSigner = RuntimeDeferred.Cached { testBasis.signer("proof") },
                proofExpiration = 1.hours,
                config = testConfig
            )
        }.let { server ->
            server.test({}) {
                // Insert a disabled TOTP secret
                val totpSecret = TotpSecret(
                    subjectId = TestUser.idString(userId),
                    subjectType = TestUser.name,
                    secretBase32 = testSecretBase32,
                    label = "test",
                    issuer = "TestApp",
                    period = 30.seconds,
                    digits = 6,
                    algorithm = TotpHashAlgorithm.SHA1,
                    establishedAt = Clock.System.now(),
                    lastUsedAt = Clock.System.now(),
                    disabledAt = Clock.System.now()  // Disabled
                )
                execute { server.totpEndpoints.modelInfo.table().insert(listOf(totpSecret)) }

                // Try with a valid code for the disabled secret
                val currentCode = totpSecret.code

                // Should fail because the secret is disabled
                assertFailsWith<BadRequestException>("Disabled TOTP should be rejected") {
                    server.totpEndpoints.prove.test(
                        null, IdentificationAndPassword(
                            type = "TestUser",
                            property = "TestUser/_id",
                            value = userId.toString(),
                            password = currentCode
                        )
                    )
                }
            }
        }
    }

    @Test
    fun `TOTP codes are time-based and change`() = runBlocking {
        // Create a TOTP secret
        val totpSecret = TotpSecret(
            subjectId = "test",
            subjectType = "Test",
            secretBase32 = testSecretBase32,
            label = "test",
            issuer = "TestApp",
            period = 30.seconds,
            digits = 6,
            algorithm = TotpHashAlgorithm.SHA1,
            establishedAt = Clock.System.now()
        )

        // Generate a code
        val code = totpSecret.code

        // The code should be 6 digits
        assertEquals(6, code.length)
        assertTrue(code.all { it.isDigit() })
    }

    @Test
    fun `TOTP generator validates correct codes`() = runBlocking {
        val totpSecret = TotpSecret(
            subjectId = "test",
            subjectType = "Test",
            secretBase32 = testSecretBase32,
            label = "test",
            issuer = "TestApp",
            period = 30.seconds,
            digits = 6,
            algorithm = TotpHashAlgorithm.SHA1,
            establishedAt = Clock.System.now()
        )

        val currentCode = totpSecret.code
        val now = java.time.Instant.now()

        // The generator should validate the current code
        assertTrue(totpSecret.generator.isValid(currentCode, now))

        // An invalid code should not validate
        assertFalse(totpSecret.generator.isValid("000000", now))
    }

    @Test
    fun `multiple TOTP secrets for different users are isolated`() = runBlocking {
        TestUser.users.clear()
        val userId1 = Uuid.random()
        val user1 = TestUser(userId1, "user1@example.com")
        TestUser.users[userId1] = user1

        val userId2 = Uuid.random()
        val user2 = TestUser(userId2, "user2@example.com")
        TestUser.users[userId2] = user2

        // Different secrets for different users
        val secret1 = ByteArray(32) { (it + 1).toByte() }
        val secret2 = ByteArray(32) { (it + 100).toByte() }
        val secretBase32_1 = Base32().encodeToString(secret1)
        val secretBase32_2 = Base32().encodeToString(secret2)

        object : ServerBuilder() {
            val database = setting("database", Database.Settings("ram"))
            val cache = setting("cache", Cache.Settings("ram"))

            init {
                registerBasicMediaTypeCoders()
                register(TestUser)
            }

            val totpEndpoints = path.path("auth").path("totp") include TimeBasedOTPProofEndpoints(
                database = database,
                cache = cache,
                proofSigner = RuntimeDeferred.Cached { testBasis.signer("proof") },
                proofExpiration = 1.hours,
                config = testConfig
            )
        }.let { server ->
            server.test({}) {
                // Insert TOTP secrets for both users
                val totpSecret1 = TotpSecret(
                    subjectId = TestUser.idString(userId1),
                    subjectType = TestUser.name,
                    secretBase32 = secretBase32_1,
                    label = "user1",
                    issuer = "TestApp",
                    period = 30.seconds,
                    digits = 6,
                    algorithm = TotpHashAlgorithm.SHA1,
                    establishedAt = Clock.System.now(),
                    lastUsedAt = Clock.System.now()
                )
                val totpSecret2 = TotpSecret(
                    subjectId = TestUser.idString(userId2),
                    subjectType = TestUser.name,
                    secretBase32 = secretBase32_2,
                    label = "user2",
                    issuer = "TestApp",
                    period = 30.seconds,
                    digits = 6,
                    algorithm = TotpHashAlgorithm.SHA1,
                    establishedAt = Clock.System.now(),
                    lastUsedAt = Clock.System.now()
                )
                execute { server.totpEndpoints.modelInfo.table().insert(listOf(totpSecret1, totpSecret2)) }

                // User1's code should work for user1
                val code1 = totpSecret1.code
                val proof1 = server.totpEndpoints.prove.test(
                    null, IdentificationAndPassword(
                        type = "TestUser",
                        property = "TestUser/_id",
                        value = userId1.toString(),
                        password = code1
                    )
                )
                assertNotNull(proof1)

                // User1's code should NOT work for user2
                assertFailsWith<BadRequestException>("User1's code should not work for user2") {
                    server.totpEndpoints.prove.test(
                        null, IdentificationAndPassword(
                            type = "TestUser",
                            property = "TestUser/_id",
                            value = userId2.toString(),
                            password = code1
                        )
                    )
                }

                // User2's code should work for user2
                val code2 = totpSecret2.code
                val proof2 = server.totpEndpoints.prove.test(
                    null, IdentificationAndPassword(
                        type = "TestUser",
                        property = "TestUser/_id",
                        value = userId2.toString(),
                        password = code2
                    )
                )
                assertNotNull(proof2)
            }
        }
    }

    /**
     * Security regression: the rate-limit key must be built from the NORMALIZED identifier, so that
     * case/whitespace variants of one account share a single bucket. If the key were derived from the
     * raw value, an attacker could dodge the limiter (and its exponential backoff) by varying case.
     */
    @Test
    fun `rate limiter shares one bucket across case variants of the same identifier`() = runBlocking {
        TestUser.users.clear()
        val userId = Uuid.random()
        val user = TestUser(userId, "test@example.com")
        TestUser.users[userId] = user

        object : ServerBuilder() {
            val database = setting("database", Database.Settings("ram"))
            val cache = setting("cache", Cache.Settings("ram"))

            init {
                registerBasicMediaTypeCoders()
                register(TestUser)
            }

            val totpEndpoints = path.path("auth").path("totp") include TimeBasedOTPProofEndpoints(
                database = database,
                cache = cache,
                proofSigner = RuntimeDeferred.Cached { testBasis.signer("proof") },
                proofExpiration = 1.hours,
                config = testConfig
            )
        }.let { server ->
            server.test({}) {
                execute {
                    server.totpEndpoints.modelInfo.table().insert(
                        listOf(
                            TotpSecret(
                                subjectId = TestUser.idString(userId),
                                subjectType = TestUser.name,
                                secretBase32 = testSecretBase32,
                                label = "test",
                                issuer = "TestApp",
                                period = 30.seconds,
                                digits = 6,
                                algorithm = TotpHashAlgorithm.SHA1,
                                establishedAt = Clock.System.now(),
                                lastUsedAt = Clock.System.now()
                            )
                        )
                    )
                }

                // Five distinct case variants that all normalize to "test@example.com". The default limit
                // is 5 attempts; five failing attempts across these variants must fill ONE shared bucket.
                val emailVariants = listOf(
                    "Test@example.com",
                    "tEst@example.com",
                    "teSt@example.com",
                    "tesT@example.com",
                    "TEST@example.com",
                )
                for (variant in emailVariants) {
                    assertFailsWith<BadRequestException> {
                        server.totpEndpoints.prove.test(
                            null, IdentificationAndPassword("TestUser", "email", variant, "000000")
                        )
                    }
                }

                // A sixth attempt with yet another distinct variant must be blocked by the shared limiter.
                val blocked = assertFailsWith<BadRequestException> {
                    server.totpEndpoints.prove.test(
                        null, IdentificationAndPassword("TestUser", "email", "TesT@example.com", "000000")
                    )
                }
                assertTrue(
                    blocked.message.contains("Too many attempts"),
                    "Expected the shared rate limiter to block, but got: ${blocked.message}"
                )
            }
        }
    }

    /** The account name and issuer from an `otpauth://totp/Issuer:AccountName?...` URI. */
    private fun otpAuthLabel(url: String): String =
        URLDecoder.decode(url.substringAfter("otpauth://totp/").substringBefore("?"), Charsets.UTF_8)

    @Test
    fun `establish puts the supplied account name in the URI instead of the label`() = runBlocking {
        TestUser.users.clear()
        val userId = Uuid.random()
        val user = TestUser(userId, "test@example.com")
        TestUser.users[userId] = user

        object : ServerBuilder() {
            val database = setting("database", Database.Settings("ram"))
            val cache = setting("cache", Cache.Settings("ram"))

            init {
                register(TestUser)
                registerBasicMediaTypeCoders()
            }

            val totpEndpoints = path.path("auth").path("totp") include TimeBasedOTPProofEndpoints(
                database = database,
                cache = cache,
                proofSigner = RuntimeDeferred.Cached { testBasis.signer("proof") },
                proofExpiration = 1.hours,
                config = testConfig,
                accountName = { (it as TestUser).email },
            )
        }.let { server ->
            server.test({}) {
                @Suppress("UNCHECKED_CAST")
                val auth = TestUser.testAuth(user) as Authentication<HasId<*>>
                val url = server.totpEndpoints.establish.test(auth, EstablishTotp("Work Phone"))

                val label = otpAuthLabel(url)
                assertTrue(label.endsWith(":test@example.com"), "Unexpected otpauth label: $label")
                assertFalse("Work Phone" in label)

                // The user's own name for the secret is still what gets stored
                val stored = execute { server.totpEndpoints.modelInfo.table().find(Condition.Always).toList() }.single()
                assertEquals("Work Phone", stored.label)
            }
        }
    }

    @Test
    fun `establish falls back to the label when no account name is supplied`() = runBlocking {
        TestUser.users.clear()
        val userId = Uuid.random()
        val user = TestUser(userId, "test@example.com")
        TestUser.users[userId] = user

        object : ServerBuilder() {
            val database = setting("database", Database.Settings("ram"))
            val cache = setting("cache", Cache.Settings("ram"))

            init {
                register(TestUser)
                registerBasicMediaTypeCoders()
            }

            val totpEndpoints = path.path("auth").path("totp") include TimeBasedOTPProofEndpoints(
                database = database,
                cache = cache,
                proofSigner = RuntimeDeferred.Cached { testBasis.signer("proof") },
                proofExpiration = 1.hours,
                config = testConfig,
            )
        }.let { server ->
            server.test({}) {
                @Suppress("UNCHECKED_CAST")
                val auth = TestUser.testAuth(user) as Authentication<HasId<*>>
                val url = server.totpEndpoints.establish.test(auth, EstablishTotp("Work Phone"))

                val label = otpAuthLabel(url)
                assertTrue(label.endsWith(":Work Phone"), "Unexpected otpauth label: $label")
            }
        }
    }

    private class FactorChanges : AuthEventListener {
        val changes = mutableListOf<AuthEvent.FactorChanged.Change>()

        context(runtime: ServerRuntime)
        override suspend fun onEvent(event: AuthEvent) {
            if (event is AuthEvent.FactorChanged) changes += event.change
        }
    }

    private inner class ReplacementServer : ServerBuilder() {
        val database = setting("database", Database.Settings("ram"))
        val cache = setting("cache", Cache.Settings("ram"))

        init {
            register(TestUser)
            registerBasicMediaTypeCoders()
        }

        val factorChanges = install(FactorChanges())

        val totpEndpoints = path.path("auth").path("totp") include TimeBasedOTPProofEndpoints(
            database = database,
            cache = cache,
            proofSigner = RuntimeDeferred.Cached { testBasis.signer("proof") },
            proofExpiration = 1.hours,
            config = testConfig,
        )
    }

    /** Runs [block] with a user who already has a confirmed TOTP secret, which is passed in. */
    private fun withConfirmedSecret(
        block: suspend context(TestRunner<*>) (ReplacementServer, Authentication<HasId<*>>, TotpSecret) -> Unit
    ) = runBlocking {
        TestUser.users.clear()
        val userId = Uuid.random()
        val user = TestUser(userId, "test@example.com")
        TestUser.users[userId] = user

        val server = ReplacementServer()
        server.test({}) {
            val existing = TotpSecret(
                subjectId = TestUser.idString(userId),
                subjectType = TestUser.name,
                secretBase32 = testSecretBase32,
                label = "Old Phone",
                issuer = "TestApp",
                period = 30.seconds,
                digits = 6,
                algorithm = TotpHashAlgorithm.SHA1,
                establishedAt = Clock.System.now(),
                lastUsedAt = Clock.System.now(),
            )
            execute { server.totpEndpoints.modelInfo.table().insert(listOf(existing)) }

            @Suppress("UNCHECKED_CAST")
            block(server, TestUser.testAuth(user) as Authentication<HasId<*>>, existing)
        }
    }

    context(_: TestRunner<*>)
    private suspend fun ReplacementServer.proveWith(secret: TotpSecret) = totpEndpoints.prove.test(
        null, IdentificationAndPassword(
            type = "TestUser",
            property = "TestUser/_id",
            value = secret.subjectId,
            password = secret.code,
        )
    )

    context(_: TestRunner<*>)
    private suspend fun ReplacementServer.secrets() = execute { totpEndpoints.modelInfo.table().find(Condition.Always).toList() }

    @Test
    fun `an abandoned replacement leaves the confirmed secret working`() = withConfirmedSecret { server, auth, existing ->
        server.totpEndpoints.establish.test(auth, EstablishTotp("New Phone"))

        // Setup was never confirmed, so the old authenticator must still sign in
        assertNotNull(server.proveWith(existing))
        assertNull(server.secrets().single { it._id == existing._id }.disabledAt)
    }

    @Test
    fun `confirming a replacement retires the old secret`() = withConfirmedSecret { server, auth, existing ->
        server.totpEndpoints.establish.test(auth, EstablishTotp("New Phone"))
        val replacement = server.secrets().single { it._id != existing._id }

        server.totpEndpoints.confirm.test(auth, replacement.code)

        val after = server.secrets()
        assertNotNull(after.single { it._id == replacement._id }.lastUsedAt)
        val old = after.single { it._id == existing._id }
        assertNotNull(old.disabledAt)
        assertEquals("", old.secretBase32)
        assertFailsWith<BadRequestException> { server.proveWith(existing) }
    }

    @Test
    fun `a code from the old authenticator does not confirm the replacement`() =
        withConfirmedSecret { server, auth, existing ->
            server.totpEndpoints.establish.test(auth, EstablishTotp("New Phone"))

            assertFailsWith<BadRequestException> { server.totpEndpoints.confirm.test(auth, existing.code) }

            val replacement = server.secrets().single { it._id != existing._id }
            assertNull(replacement.lastUsedAt)
            assertNull(server.secrets().single { it._id == existing._id }.disabledAt)
        }

    @Test
    fun `an unconfirmed secret cannot be used to sign in`() =
        withConfirmedSecret { server, auth, existing ->
            server.totpEndpoints.establish.test(auth, EstablishTotp("New Phone"))
            val replacement = server.secrets().single { it._id != existing._id }

            assertFailsWith<BadRequestException> { server.proveWith(replacement) }

            // Nothing changed: the replacement is still unconfirmed and the old secret still active
            val after = server.secrets()
            assertNull(after.single { it._id == replacement._id }.lastUsedAt)
            assertNull(after.single { it._id == existing._id }.disabledAt)
        }

    @Test
    @Suppress("DEPRECATION")
    fun `the deprecated existing path still confirms`() =
        withConfirmedSecret { server, auth, existing ->
            server.totpEndpoints.establish.test(auth, EstablishTotp("New Phone"))
            val replacement = server.secrets().single { it._id != existing._id }

            server.totpEndpoints.confirmExisting.test(auth, replacement.code)

            assertNotNull(server.secrets().single { it._id == replacement._id }.lastUsedAt)
            assertNotNull(server.secrets().single { it._id == existing._id }.disabledAt)
        }

    @Test
    fun `starting setup again replaces the unfinished one but not the confirmed one`() =
        withConfirmedSecret { server, auth, existing ->
            server.totpEndpoints.establish.test(auth, EstablishTotp("First Try"))
            server.totpEndpoints.establish.test(auth, EstablishTotp("Second Try"))

            val active = server.secrets().filter { it.disabledAt == null }
            assertEquals(setOf("Old Phone", "Second Try"), active.map { it.label }.toSet())
        }

    @Test
    fun `confirming, replacing and revoking a secret are each reported once, failed attempts are not`() = runBlocking {
        val user = TestUser(Uuid.random(), "factors@example.com")
        TestUser.users[user._id] = user
        val server = ReplacementServer()
        server.test({}) {
            @Suppress("UNCHECKED_CAST")
            val auth = TestUser.testAuth(user) as Authentication<HasId<*>>
            suspend fun pending() = server.secrets().single { it.disabledAt == null && it.lastUsedAt == null }

            server.totpEndpoints.establish.test(auth, EstablishTotp("Phone"))
            assertFailsWith<BadRequestException> { server.totpEndpoints.confirm.test(auth, "000000") }
            assertEquals(listOf(), server.factorChanges.changes)
            server.totpEndpoints.confirm.test(auth, pending().code)
            assertEquals(listOf(AuthEvent.FactorChanged.Change.Added), server.factorChanges.changes)

            server.totpEndpoints.establish.test(auth, EstablishTotp("Abandoned"))
            server.totpEndpoints.establish.test(auth, EstablishTotp("New Phone"))
            server.totpEndpoints.confirm.test(auth, pending().code)
            assertEquals(
                listOf(AuthEvent.FactorChanged.Change.Added, AuthEvent.FactorChanged.Change.Replaced),
                server.factorChanges.changes,
            )

            val active = server.secrets().single { it.disabledAt == null }
            server.totpEndpoints.rest.modify.test(active._id, auth, Modification<TotpSecret> { it.disabledAt assign Clock.System.now() })
            assertEquals(
                listOf(AuthEvent.FactorChanged.Change.Added, AuthEvent.FactorChanged.Change.Replaced, AuthEvent.FactorChanged.Change.Removed),
                server.factorChanges.changes,
            )
        }
    }

    @Test
    fun `spellings of one id share an attempt limit`() = runBlocking {
        TestUser.users.clear()
        val userId = Uuid.random()
        val user = TestUser(userId, "test@example.com")
        TestUser.users[userId] = user

        object : ServerBuilder() {
            val database = setting("database", Database.Settings("ram"))
            val cache = setting("cache", Cache.Settings("ram"))

            init {
                registerBasicMediaTypeCoders()
                register(TestUser)
            }

            val totpEndpoints = path.path("auth").path("totp") include TimeBasedOTPProofEndpoints(
                database = database,
                cache = cache,
                proofSigner = RuntimeDeferred.Cached { testBasis.signer("proof") },
                proofExpiration = 1.hours,
                config = testConfig
            )
        }.let { server ->
            server.test({}) {
                // Insert a TOTP secret
                val totpSecret = TotpSecret(
                    subjectId = TestUser.idString(userId),
                    subjectType = TestUser.name,
                    secretBase32 = testSecretBase32,
                    label = "test",
                    issuer = "TestApp",
                    period = 30.seconds,
                    digits = 6,
                    algorithm = TotpHashAlgorithm.SHA1,
                    establishedAt = Clock.System.now(),
                    lastUsedAt = Clock.System.now()
                )
                execute { server.totpEndpoints.modelInfo.table().insert(listOf(totpSecret)) }

                val id = userId.toString()
                repeat(5) {
                    assertFailsWith<BadRequestException> {
                        server.totpEndpoints.prove.test(
                            null, IdentificationAndPassword("TestUser", "TestUser/_id", if (it % 2 == 0) id else userId.toHexString(), "000000")
                        )
                    }
                }
                val blocked = assertFailsWith<BadRequestException> {
                    server.totpEndpoints.prove.test(null, IdentificationAndPassword("TestUser", "TestUser/_id", id.uppercase(), "000000"))
                }
                assertTrue(blocked.message.contains("Too many attempts"), blocked.message)
            }
        }
    }
}
