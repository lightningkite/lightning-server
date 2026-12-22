package com.lightningkite.lightningserver.auth

import com.lightningkite.lightningserver.BadRequestException
import com.lightningkite.lightningserver.ForbiddenException
import com.lightningkite.lightningserver.UnauthorizedException
import com.lightningkite.lightningserver.data.Caching
import com.lightningkite.lightningserver.data.Request
import com.lightningkite.lightningserver.data.SerializableCache
import com.lightningkite.lightningserver.http.HttpHeader
import com.lightningkite.lightningserver.runtime.Engine
import com.lightningkite.lightningserver.http.HttpHeaderValue
import com.lightningkite.lightningserver.logger
import com.lightningkite.lightningserver.pathing.PathSpec
import com.lightningkite.lightningserver.runtime.Execution
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.services.data.Unsafe
import com.lightningkite.services.database.HasId
import com.lightningkite.services.serializers.WireId
import kotlinx.serialization.*
import kotlinx.serialization.builtins.NothingSerializer
import kotlinx.serialization.builtins.nullable
import kotlin.time.Instant

/**
 * Factory function for creating [Authentication] instances.
 *
 * This is the primary way to create authentication tokens. It handles ID serialization
 * and cache initialization automatically.
 *
 * @param principalType The type of principal being authenticated
 * @param id The ID of the authenticated subject
 * @param sessionId Optional session identifier for tracking user sessions
 * @param sessionIssuedAt When the subject last proved their identity for this session (defaults to current time).
 *   [AuthRequirement] `maxAge` checks measure from this.
 * @param tokenIssuedAt When the access token carrying this authentication was minted, or null if it didn't come
 *   from an access token. Token formats set this themselves when creating a token.
 * @param expiration When the authentication expires (null = no expiration)
 * @param scopes The scopes granted to this authentication (defaults to root)
 * @param fromMasquerade If this is a masquerade, the original authentication
 * @param cache Optional cache for storing fetched data
 * @param audience The one resource this authentication is for (RFC 8707), or null for this server's own API
 * @return A new [Authentication] instance
 */
context(server: Engine)
public fun <SUBJECT : HasId<ID>, ID : Comparable<ID>> Authentication(
    principalType: PrincipalType<SUBJECT, ID>,
    id: ID,
    sessionId: String?,
    sessionIssuedAt: Instant = server.clock.now(),
    tokenIssuedAt: Instant? = null,
    expiration: Instant? = null,
    scopes: Set<GrantedScope> = setOf(GrantedScope.root),
    fromMasquerade: Authentication<*>? = null,
    cache: SerializableCache<Authentication<SUBJECT>>? = null,
    audience: String? = null,
): Authentication<SUBJECT> =
    @OptIn(Unsafe::class) // SAFETY: Invariants upheld by function signature and type params.
    Authentication.fromRawParts(
        principalType = principalType,
        id = id,
        rawId = principalType.idString(id),
        sessionId = sessionId,
        sessionIssuedAt = sessionIssuedAt,
        tokenIssuedAt = tokenIssuedAt,
        expiration = expiration,
        scopes = scopes,
        fromMasquerade = fromMasquerade,
        cache = cache,
        audience = audience,
    )

/**
 * Represents an authenticated entity with associated permissions and metadata.
 *
 * [Authentication] is the core authentication token used throughout Lightning Server.
 * It encapsulates:
 * - The **subject** (who is authenticated)
 * - The **scopes** (what they can access)
 * - **Temporal constraints** (when issued, when it expires)
 * - **Session tracking** (sessionId)
 * - **Masquerading support** (fromMasquerade)
 * - **Caching** for expensive lookups
 *
 * ## Creating Authentication
 *
 * Use the factory function with a [PrincipalType]:
 * ```kotlin
 * context(server: ServerRuntime) {
 *     val auth = Authentication(
 *         principalType = UserPrincipal,
 *         id = userId,
 *         sessionId = "session-abc-123",
 *         scopes = setOf(GrantedScope("api:read"), GrantedScope("api:write"))
 *     )
 * }
 * ```
 *
 * ## Accessing the Subject
 *
 * ```kotlin
 * context(server: ServerRuntime) {
 *     val userId: UUID = auth.id
 *     val user: User = auth.fetch() // Cached automatically
 * }
 * ```
 *
 * ## Masquerading
 *
 * Masquerading allows one authenticated user to impersonate another. This is useful
 * for support/admin scenarios. The original authentication is preserved in [fromMasquerade].
 *
 * ```kotlin
 * val adminAuth = Authentication(AdminPrincipal, adminId, ...)
 * val masqueradeAuth = Authentication(
 *     UserPrincipal,
 *     targetUserId,
 *     fromMasquerade = adminAuth,
 *     scopes = adminAuth.scopes // Inherit admin's scopes
 * )
 * ```
 *
 * ## Caching
 *
 * Authentication includes a [cache] for storing expensive-to-compute values.
 * Use [AuthCacheKey] to define cached computations:
 * ```kotlin
 * val userData = auth[userDataCacheKey]
 * ```
 *
 * @param SUBJECT The type of authenticated entity
 * @property principalName The name of the principal type (for deserialization)
 * @property rawId The serialized ID of the subject
 * @property sessionId Optional session identifier for tracking
 * @property sessionIssuedAt When the subject last proved their identity for this session. For a session-backed
 *   authentication this is the session's `authenticatedAt`, which sub-sessions and refreshed access tokens inherit,
 *   so `maxAge` requirements measure time since the user actually authenticated.
 * @property tokenIssuedAt When the access token carrying this authentication was minted. Null when the
 *   authentication didn't come from an access token (refresh tokens used directly, masquerades, test auths).
 * @property expiration When this authentication expires (null = no expiration)
 * @property scopes The permissions granted to this authentication
 * @property fromMasquerade If masquerading, the original authentication
 * @property cache Cache for storing computed values
 * @property audience The one resource this authentication is for, such as `https://example.com/mcp` for a token an
 *   OAuth client got for an MCP server, or null for this server's own API.  Only a resource that checks it (see
 *   `BearerChallenge`) refuses a token for another audience; elsewhere the scopes alone limit what it can do.
 *
 * @see PrincipalType
 * @see GrantedScope
 * @see AuthRequirement
 */
@Serializable
@ConsistentCopyVisibility
public data class Authentication<SUBJECT : HasId<*>> private constructor(
    // Wire ids keep tiny tokens small; never reuse one.
    @WireId(1) public val principalName: String,
    @WireId(2) public val rawId: String,
    @WireId(3) public val sessionId: String?,
    @WireId(4) public val sessionIssuedAt: Instant,
    @WireId(5) public val tokenIssuedAt: Instant? = null,
    @WireId(6) public val expiration: Instant? = null,
    @WireId(7) public val scopes: Set<GrantedScope> = setOf(GrantedScope.root),
    @WireId(8) public val fromMasquerade: Authentication<*>? = null,
    @WireId(9) override val cache: SerializableCache<Authentication<SUBJECT>> = SerializableCache(),
    @WireId(10) public val audience: String? = null,
) : Caching<Authentication<SUBJECT>> {
    public companion object {
        @Unsafe("Principal id must match expected type and be serialized correctly")
        context(_: Engine)
        internal fun <SUBJECT : HasId<*>> fromRawParts(
            principalType: PrincipalType<SUBJECT, *>,
            id: Comparable<*>,
            rawId: String,
            sessionId: String?,
            sessionIssuedAt: Instant,
            tokenIssuedAt: Instant?,
            expiration: Instant?,
            scopes: Set<GrantedScope>,
            fromMasquerade: Authentication<*>?,
            cache: SerializableCache<Authentication<SUBJECT>>?,
            audience: String?,
        ): Authentication<SUBJECT> {
            val auth = Authentication(
                principalName = principalType.name,
                rawId = rawId,
                sessionId = sessionId,
                sessionIssuedAt = sessionIssuedAt,
                tokenIssuedAt = tokenIssuedAt,
                expiration = expiration,
                scopes = scopes,
                fromMasquerade = fromMasquerade,
                cache = cache ?: SerializableCache(),
                audience = audience,
            )
            auth.cachedType = principalType
            auth.cachedId = id

            return auth
        }
    }

    // typed parameters

    @Transient
    private var cachedType: PrincipalType<SUBJECT, *>? = null

    /**
     * Retrieves the [PrincipalType] for this authentication.
     *
     * This property lazily resolves the principal type from the server's registry
     * and caches it for subsequent access.
     *
     * @throws UnauthorizedException if the principal type is not registered
     */
    @Suppress("UNCHECKED_CAST")
    context(server: Engine)
    public val untypedPrincipal: PrincipalType<SUBJECT, *>
        get() = cachedType
            ?: (server.server.principalTypes[principalName] as? PrincipalType<SUBJECT, *>)?.also { cachedType = it }
            ?: throw UnauthorizedException("Principal type $principalName is unrecognized")

    @Transient
    private var cachedId: Comparable<*>? = null

    /**
     * Retrieves the deserialized ID for this authentication's subject.
     *
     * The ID is lazily deserialized from [rawId] and cached for subsequent access.
     */
    context(server: Engine)
    public val untypedId: Comparable<*>
        get() = cachedId
            ?: server.internalSerialization.stringArrayFormat
                .decodeFromString(untypedPrincipal.idSerializer, rawId)
                .also { cachedId = it }

    /**
     * Pre-populates the cache with values for the given keys.
     *
     * This is useful for eagerly loading data that will be needed to avoid
     * multiple round trips or N+1 queries.
     *
     * @param keys The cache keys to pre-populate
     */
    context(server: ServerRuntime)
    public suspend fun precache(keys: Iterable<AuthCacheKey<SUBJECT, *>>) {
        for (key in keys) cache.get(key, this)
    }

    override fun toString(): String = listOfNotNull(
        fromMasquerade?.let { "$it masquerading as" },
        principalName,
        rawId,
    ).joinToString(" ")

    public fun toDebugString(): String = listOfNotNull(
        fromMasquerade?.let { "$it masquerading as" },
        principalName,
        rawId,
        cache.let { "cached: $it" },
    ).joinToString(" ")

    public fun copy(
        expiration: Instant? = this.expiration,
        tokenIssuedAt: Instant? = this.tokenIssuedAt,
        scopes: Set<GrantedScope> = this.scopes,
        audience: String? = this.audience,
    ): Authentication<SUBJECT> = Authentication(
        principalName = this.principalName,
        rawId = this.rawId,
        sessionId = this.sessionId,
        sessionIssuedAt = this.sessionIssuedAt,
        tokenIssuedAt = tokenIssuedAt,
        expiration = expiration,
        scopes = scopes,
        fromMasquerade = this.fromMasquerade,
        cache = this.cache,
        audience = audience,
    )

    // caching

    @Suppress("UNCHECKED_CAST")
    public object CacheKey : Request.CacheKey<PathSpec, Authentication<*>?> {
        override val id: String = "authentication"

        @OptIn(ExperimentalSerializationApi::class)
        override val serializer: KSerializer<Authentication<*>?> =
            serializer(NothingSerializer()).nullable as KSerializer<Authentication<*>?>

        // Claude: a sub-request or sub-socket shares its carrier's cache but may bring its own credential,
        // so an anonymous carrier must not cache "anonymous" for it.
        override val cachesNull: Boolean get() = false

        /**
         * Reads the request's credentials with [authReaders], then applies any masquerade.
         *
         * A reader's [UnauthorizedException] gains a `WWW-Authenticate: Bearer error="invalid_token"` challenge
         * unless it has one.
         *
         * The audience check is not here but in [Request.authentication]: a `/meta/bulk` part shares its carrier's cache,
         * so what is calculated here may have been calculated for another path.
         */
        context(server: ServerRuntime)
        override suspend fun calculate(input: Request<*>): Authentication<*>? = try {
            server.server.authReaders.sortedByDescending { it.priority }.firstNotNullOfOrNull { reader ->
                val auth = reader.read(input) ?: return@firstNotNullOfOrNull null

                auth.masquerade(input) ?: auth
            }
        } catch (e: UnauthorizedException) {
            if (e.headers[HttpHeader.WWWAuthenticate] != null) throw e
            throw UnauthorizedException(e.detail, e.message, e.data, e, bearerChallenge(input, "invalid_token", scopes = null))
        }

        context(server: ServerRuntime)
        private suspend fun Authentication<*>.masquerade(request: Request<*>): Authentication<*>? {
            // Claude: browsers cannot set WebSocket headers, so clients send it as a query parameter there.
            val header = request.headers[HttpHeader.XMasquerade]
                ?: request.queryParameters
                    .find { it.first.equals(HttpHeader.XMasquerade, ignoreCase = true) }
                    ?.let { HttpHeaderValue.parse(HttpHeader.XMasquerade, it.second) }
                ?: return null

            val masquerade = header.root

            val validEncodings = mapOf(
                "str-array" to server.externalSerialization.stringArrayFormat,
                "json" to server.externalSerialization.json
            )

            if (!masquerade.contains('/')) throw BadRequestException(
                """Invalid masquerade value. Expected to be in the form: <principal-name>/<subject-id> (; encoding=[${
                    validEncodings.keys.withIndex().joinToString(" | ") { (idx, enc) ->
                        if (idx == 0) "${enc}(default)"
                        else enc
                    }
                }])"""
            )

            val principalName = masquerade.substringBefore('/')
            val principal = server.server.principalTypes[principalName] as? PrincipalType<HasId<*>, *>
                ?: throw BadRequestException("Principal type $principalName is unrecognized for masquerade")

            val encoding = header.parameters["encoding"]
                ?.let {
                    validEncodings[it] ?: throw BadRequestException("Invalid encoding type. Supported types are ${validEncodings.keys}")
                }
                ?: validEncodings.values.first()

            val idString = masquerade.substringAfter('/')
            val id = try {
                encoding.decodeFromString(principal.idSerializer, idString)
            } catch (e: IllegalArgumentException) {
                // Not just SerializationException: serializers such as Uuid's reject input with a plain IllegalArgumentException.
                throw BadRequestException(
                    message = "Invalid masquerade id: ${e.message}",
                    data = idString,
                    cause = e
                )
            }

            @OptIn(Unsafe::class) // SAFETY: serialization and types are checked above when deserializing
            val mask = Authentication.fromRawParts(
                principalType = principal,
                id = id,
                rawId = server.internalSerialization.stringArrayFormat.encodeToString(principal.idSerializer as KSerializer<Any?>, id),
                sessionId = null,
                // Masquerading is not re-authenticating; maxAge must still see the original time.
                sessionIssuedAt = this.sessionIssuedAt,
                tokenIssuedAt = null,
                expiration = this.expiration,
                scopes = this.scopes,
                fromMasquerade = this,
                // Not this one's cache: it holds the original subject and values calculated from it.
                cache = null,
                audience = this.audience,
            )

            return if (principal.permitMasquerade(this, mask)) mask
            else {
                server.logger.warn { "$this denied masquerade as $masquerade" }
                throw ForbiddenException("You are not allowed to masquerade as $masquerade")
            }
        }
    }

    /**
     * Interface for reading [Authentication] from HTTP requests.
     *
     * Readers extract authentication information from requests (e.g., from headers,
     * cookies, query parameters) and construct [Authentication] instances.
     *
     * Multiple readers can be registered, and they are tried in priority order
     * (highest priority first) until one successfully reads authentication.
     *
     * ## Implementing a Reader
     *
     * ```kotlin
     * object BearerTokenReader : Authentication.Reader<User> {
     *     override val priority = 100.0 // Higher priority = checked first
     *
     *     context(server: ServerRuntime)
     *     override suspend fun read(request: Request<*>): Authentication<User>? {
     *         val token = request.headers[HttpHeader.Authorization]
     *             ?.root
     *             ?.removePrefix("Bearer ")
     *             ?: return null
     *
     *         val userId = validateToken(token) ?: return null
     *         return Authentication(UserPrincipal, userId, sessionId = null)
     *     }
     * }
     * ```
     *
     * ## Registering Readers
     *
     * ```kotlin
     * object Server : ServerBuilder() {
     *     init {
     *         authReaders.register(BearerTokenReader)
     *     }
     * }
     * ```
     *
     * @param SUBJECT The type of subject this reader can authenticate
     * @property priority Priority for this reader (higher = checked first)
     */
    public fun interface Reader<SUBJECT : HasId<*>> {
        public val priority: Double get() = 0.0

        context(server: ServerRuntime)
        public suspend fun read(request: Request<*>): Authentication<SUBJECT>?
    }
}

@Suppress("UNCHECKED_CAST")
context(server: Engine)
public val <SUBJECT : HasId<ID>, ID : Comparable<ID>> Authentication<SUBJECT>.principalType: PrincipalType<SUBJECT, ID>
    get() = untypedPrincipal as PrincipalType<SUBJECT, ID>

@Suppress("UNCHECKED_CAST")
context(server: Engine)
public val <ID : Comparable<*>> Authentication<out HasId<out ID>>.id: ID
    get() = untypedId as ID

@Suppress("UNCHECKED_CAST", "UPPER_BOUND_VIOLATED_IN_TYPE_OPERATOR_OR_PARAMETER_BOUNDS_WARNING")
context(server: ServerRuntime)
public suspend fun <SUBJECT : HasId<*>> Authentication<SUBJECT>.fetch(): SUBJECT =
    cache.getOrPut(untypedPrincipal.subjectCacheKey) {
        (untypedPrincipal as PrincipalType<SUBJECT, Comparable<*>>).fetch(
            untypedId
        )
    }