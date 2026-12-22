// by Claude
package com.lightningkite.lightningserver.sessions.token

import com.lightningkite.lightningserver.auth.*
import com.lightningkite.lightningserver.definition.RuntimeDeferred
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.encryption.*
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.runtime.test.execute
import com.lightningkite.lightningserver.runtime.test.test
import com.lightningkite.lightningserver.serialization.registerBasicMediaTypeCoders
import com.lightningkite.services.database.HasId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import org.junit.Test
import kotlin.io.encoding.Base64
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Tests for PublicTinyTokenFormat - signed token creation and validation.
 */
class PublicTinyTokenFormatTest {

    @Serializable
    data class TestUser(override val _id: Uuid = Uuid.random()) : HasId<Uuid> {
        companion object : PrincipalType<TestUser, Uuid> {
            override val idSerializer: KSerializer<Uuid> = Uuid.serializer()
            override val subjectSerializer: KSerializer<TestUser> = serializer()

            context(server: ServerRuntime)
            override suspend fun fetch(id: Uuid): TestUser = TestUser(id)
        }
    }

    @Serializable
    data class OtherUser(override val _id: Uuid = Uuid.random()) : HasId<Uuid> {
        companion object : PrincipalType<OtherUser, Uuid> {
            override val idSerializer: KSerializer<Uuid> = Uuid.serializer()
            override val subjectSerializer: KSerializer<OtherUser> = serializer()

            context(server: ServerRuntime)
            override suspend fun fetch(id: Uuid): OtherUser = OtherUser(id)
        }
    }

    private val testBasis = SecretBasis()

    object TestServer : ServerBuilder() {
        init {
            registerBasicMediaTypeCoders()
            register(TestUser)
            register(OtherUser)
        }
    }

    private fun createPublicTinyTokenFormat(
        basis: SecretBasis = testBasis,
        expiration: kotlin.time.Duration = 5.minutes,
    ): PublicTinyTokenFormat {
        return PublicTinyTokenFormat(
            hasher = RuntimeDeferred.Cached { basis.HS256("public-tiny-token-test") },
            expiration = expiration
        )
    }

    @Test
    fun `create and read valid token`() = runBlocking {
        TestServer.test({}) {
            val format = createPublicTinyTokenFormat()
            val userId = Uuid.random()

            val auth = Authentication(
                principalType = TestUser,
                id = userId,
                sessionId = "test-session-123",
                scopes = setOf(GrantedScope.root)
            )

            val token = execute { format.create(TestUser, auth) }
            assertNotNull(token)

            assert(token.startsWith("tt/TestUser/v1/")) { "Token should start with tt/principal name/version" }

            // Read back the token
            val readAuth = execute { format.read(TestUser, token) }
            assertNotNull(readAuth, "Should be able to read back the token")
            assertEquals(userId, readAuth.id)
            assertEquals("test-session-123", readAuth.sessionId)
        }
    }

    @Test
    fun `token preserves scopes`() = runBlocking {
        TestServer.test({}) {
            val format = createPublicTinyTokenFormat()
            val userId = Uuid.random()

            val scopes = setOf(
                GrantedScope("api:read"),
                GrantedScope("api:write")
            )

            val auth = Authentication(
                principalType = TestUser,
                id = userId,
                sessionId = null,
                scopes = scopes
            )

            val token = execute { format.create(TestUser, auth) }
            val readAuth = execute { format.read(TestUser, token) }

            assertNotNull(readAuth)
            assertEquals(scopes, readAuth.scopes)
        }
    }

    @Test
    fun `expired token throws TokenException`() = runBlocking {
        TestServer.test({}) {
            // Create format with already-expired tokens
            val expiredFormat = PublicTinyTokenFormat(
                hasher = RuntimeDeferred.Cached { testBasis.HS256("public-tiny-token-test") },
                expiration = (-1).seconds // Already expired
            )

            val userId = Uuid.random()
            val auth = Authentication(
                principalType = TestUser,
                id = userId,
                sessionId = null,
                scopes = setOf(GrantedScope.root)
            )

            val token = execute { expiredFormat.create(TestUser, auth) }

            assertFailsWith<TokenException>("Expired token should throw") {
                execute { expiredFormat.read(TestUser, token) }
            }
        }
    }

    @Test
    fun `wrong principal type returns null`() = runBlocking {
        TestServer.test({}) {
            val format = createPublicTinyTokenFormat()
            val userId = Uuid.random()

            val auth = Authentication(
                principalType = TestUser,
                id = userId,
                sessionId = null,
                scopes = setOf(GrantedScope.root)
            )

            val token = execute { format.create(TestUser, auth) }

            // Token starts with "tt/TestUser/v1/" so reading as OtherUser should return null
            val result = execute { format.read(OtherUser, token) }
            assertNull(result, "Token for different principal type should return null")
        }
    }

    @Test
    fun `different signing keys reject tokens`() = runBlocking {
        TestServer.test({}) {
            val basis1 = SecretBasis()
            val basis2 = SecretBasis()

            val format1 = PublicTinyTokenFormat(
                hasher = RuntimeDeferred.Cached { basis1.HS256("public-tiny-token") },
                expiration = 5.minutes
            )

            val format2 = PublicTinyTokenFormat(
                hasher = RuntimeDeferred.Cached { basis2.HS256("public-tiny-token") },
                expiration = 5.minutes
            )

            val userId = Uuid.random()
            val auth = Authentication(
                principalType = TestUser,
                id = userId,
                sessionId = null,
                scopes = setOf(GrantedScope.root)
            )

            val token1 = execute { format1.create(TestUser, auth) }

            // Token signed with key1 should not verify with key2
            assertFailsWith<TokenException>("Token from different key should fail verification") {
                execute { format2.read(TestUser, token1) }
            }
        }
    }

    @Test
    fun `sessionIssuedAt is preserved and tokenIssuedAt is the mint time`() = runBlocking {
        val mintTime = Instant.parse("2030-01-01T12:00:00.750Z")
        val sessionIssuedAt = mintTime - 1.hours
        TestServer.test({}, clock = {
            object : Clock {
                override fun now() = mintTime
            }
        }) {
            execute {
                val format = createPublicTinyTokenFormat()
                val auth = Authentication(
                    principalType = TestUser,
                    id = Uuid.random(),
                    sessionId = null,
                    sessionIssuedAt = sessionIssuedAt,
                    // Ignored: the format stamps its own mint time.
                    tokenIssuedAt = sessionIssuedAt,
                )

                val readAuth = format.read(TestUser, format.create(TestUser, auth))

                assertNotNull(readAuth)
                assertEquals(sessionIssuedAt, readAuth.sessionIssuedAt)
                assertEquals(mintTime, readAuth.tokenIssuedAt)
            }
        }
    }

    @Test
    fun `authentic token whose data does not decode throws TokenException`() = runBlocking {
        TestServer.test({}) {
            assertFailsWith<TokenException> {
                execute {
                    createPublicTinyTokenFormat().read(TestUser, byteArrayOf(1, 2, 3).let { data ->
                        "tt/TestUser/v1/" + Base64.UrlSafe.encode(
                            testBasis.HS256("public-tiny-token-test").sign(data) + data
                        )
                    })
                }
            }
        }
    }

    @Test
    fun `session ID is preserved`() = runBlocking {
        TestServer.test({}) {
            val format = createPublicTinyTokenFormat()
            val userId = Uuid.random()
            val sessionId = "unique-session-${Uuid.random()}"

            val auth = Authentication(
                principalType = TestUser,
                id = userId,
                sessionId = sessionId,
                scopes = setOf(GrantedScope.root)
            )

            val token = execute { format.create(TestUser, auth) }
            val readAuth = execute { format.read(TestUser, token) }

            assertNotNull(readAuth)
            assertEquals(sessionId, readAuth.sessionId)
        }
    }

    @Test
    fun `token relabeled for another principal type is rejected`() = runBlocking {
        TestServer.test({}) {
            val format = createPublicTinyTokenFormat()
            val auth = Authentication(principalType = TestUser, id = Uuid.random(), sessionId = null)

            val token = execute { format.create(TestUser, auth) }
            val relabeled = "tt/OtherUser/v1/" + token.removePrefix("tt/TestUser/v1/")

            assertFailsWith<TokenException> { execute { format.read(OtherUser, relabeled) } }
        }
    }

    @Test
    fun `token whose content is not a token is rejected`() = runBlocking {
        TestServer.test({}) {
            val format = createPublicTinyTokenFormat()
            for (content in listOf("", "AAAA", "not base64!")) {
                assertFailsWith<TokenException>(content) {
                    execute { format.read(TestUser, "tt/TestUser/v1/" + content) }
                }
            }
        }
    }
}
