package com.lightningkite.lightningserver.sessions.proofs

import com.lightningkite.lightningserver.BadRequestException
import com.lightningkite.lightningserver.auth.*
import com.lightningkite.lightningserver.definition.*
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.encryption.*
import com.lightningkite.lightningserver.http.HttpStatus
import com.lightningkite.lightningserver.http.post
import com.lightningkite.lightningserver.pathing.PathSpec0
import com.lightningkite.lightningserver.runtime.*
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.sessions.*
import com.lightningkite.lightningserver.sessions.proofs.extensions.constrainAttemptRate
import com.lightningkite.lightningserver.sessions.proofs.extensions.makeProof
import com.lightningkite.lightningserver.typed.*
import com.lightningkite.lightningserver.typed.sdk.*
import com.lightningkite.lightningserver.typed.sdk.SdkModule.Companion.defaultInfo
import com.lightningkite.services.cache.Cache
import com.lightningkite.services.database.optics.*
import com.lightningkite.services.database.*
import kotlinx.coroutines.flow.toList
import kotlinx.datetime.LocalDate
import kotlinx.datetime.Month
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.serialization.builtins.serializer
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

public class PasswordProofEndpoints(
    database: Runtime<Database>,
    private val cache: Runtime<Cache>,
    override val proofSigner: RuntimeDeferred<Signer> = secretBasis.signer("proof"),
    override val proofExpiration: Duration = 1.hours,
    signals: (context(ServerRuntime) (Table<PasswordSecret>) -> Table<PasswordSecret>)? = null,
    private val evaluatePassword: suspend context(ServerRuntime) (NewPasswordInfo) -> Unit = { _ -> },
) : ServerBuilder(), DirectProofMethod {

    public data class NewPasswordInfo(
        public val password: String,
        public val subjectId: String,
        public val subjectType: String,
    )

    init {
        proofMethodsRegistry.register(this)

        sdkSettings.defaultInfo = SdkModule.Info("PasswordProof", "password")
        sdkSettings.clientInterface = ProofClientEndpoints.Password::class.info()
    }

    override val info: ProofMethodInfo = ProofMethodInfo(
        via = "password",
        property = null,
        strength = 10
    )

    context(_: ServerRuntime)
    private val active
        get() = Condition<PasswordSecret> {
            it.disabledAt.eq(null) and ((it.expiresAt.eq(null) or it.expiresAt.notNull.gt(now())))
        }

    public val modelInfo: ModelInfo<HasId<*>, PasswordSecret, Uuid> =
        database.modelInfo(
            tableName = "PasswordSecret",
            auth = proofMethodAuth or AuthRequirement.IsAdmin,
            signals = { table ->
                val table = signals?.invoke(serverRuntime, table) ?: table
                table.interceptCreate {
                    // The hash property is the plain text password at this point. This intercept is what hashes the value.
                    evaluatePassword(NewPasswordInfo(it.hash, it.subjectId, it.subjectType))
                    if (it.hint?.contains(it.hash, true) == true)
                        throw BadRequestException("Hint cannot contain the password itself!")
                    it.copy(hash = it.hash.secureHash())
                }.postCreate { created ->
                    val replacesAnother = table.count(Condition {
                        it.subjectId.eq(created.subjectId) and it.subjectType.eq(created.subjectType) and
                                it._id.neq(created._id) and active
                    }) > 0
                    val change = if (replacesAnother) AuthEvent.FactorChanged.Change.Replaced else AuthEvent.FactorChanged.Change.Added
                    serverRuntime.reportAuthEvent(AuthEvent.FactorChanged(info, created.subjectType, created.subjectId, change))
                }.postChange { old, new ->
                    if (old.disabledAt != null || new.disabledAt == null) return@postChange
                    // establish retires the old password after inserting its replacement, which postCreate already reported.
                    val stillHasOne = table.count(Condition {
                        it.subjectId.eq(new.subjectId) and it.subjectType.eq(new.subjectType) and active
                    }) > 0
                    if (!stillHasOne)
                        serverRuntime.reportAuthEvent(AuthEvent.FactorChanged(info, new.subjectType, new.subjectId, AuthEvent.FactorChanged.Change.Removed))
                }
            },
            permissions = {
                val admin = Condition(AuthRequirement.IsAdmin.accepts(authOrNull))
                val mine = authOrNull?.let { a ->
                    Condition<PasswordSecret> {
                        it.subjectId.eq(a.rawId) and it.subjectType.eq(a.principalName)
                    }
                } ?: Condition.Never
                ModelPermissions(
                    create = Condition.Never,
                    read = admin or mine,
                    readMask = mask {
                        it.hash.mask("")
                    },
                    update = admin or (mine and active),
                    updateRestrictions = whitelistRestrictions {
                        it.disabledAt.canBeModified()
                    },
                    delete = Condition.Never,
                )
            }
        )

    public val rest: ModelRestEndpoints<HasId<*>, PasswordSecret, Uuid> =
        path.path("secrets") include ModelRestEndpoints(modelInfo)

    context(_: ServerRuntime)
    public suspend fun <SUBJECT : HasId<ID>, ID : Comparable<ID>> establish(
        subject: PrincipalType<SUBJECT, ID>,
        id: ID,
        password: EstablishPassword,
    ) {
        // secureHash() would store it as it is instead of hashing it.
        if (password.password.isSlowHash()) throw BadRequestException("That password can't be used. Please choose another.")
        val now = now()
        val secret = PasswordSecret(
            subjectId = subject.idString(id),
            subjectType = subject.name,
            hash = password.password,
            hint = password.hint,
            establishedAt = now
        )
        modelInfo.table().insertOne(secret)
        modelInfo.table().updateMany(
            Condition {
                Condition.And(
                    it.subjectId eq secret.subjectId,
                    it.subjectType eq secret.subjectType,
                    it.establishedAt lt now,
                    it._id neq secret._id,
                )
            },
            Modification { it.disabledAt assign now }
        )
    }

    public val establish: ApiHttpHandler<PathSpec0, HasId<*>, EstablishPassword, Unit> =
        path.path("establish").post bind explicitApiHttpHandler(
            summary = "Establish Password",
            inputType = EstablishPassword.serializer(),
            outputType = Unit.serializer(),
            description = "Set your password",
            auth = proofMethodAuth,
            errorCases = emptyList(),
            implementation = { value: EstablishPassword ->
                @Suppress("UNCHECKED_CAST")
                establish(
                    auth.untypedPrincipal as PrincipalType<HasId<Comparable<Any?>>, Comparable<Any?>>,
                    auth.untypedId as Comparable<Any?>,
                    value
                )
                Unit
            }
        )

    public override val prove: ApiHttpHandler<PathSpec0, HasId<*>?, IdentificationAndPassword, Proof> =
        path.path("prove").post bind ApiHttpHandler(
            auth = noAuth,
            summary = "Prove password ownership",
            description = "Logs in to the given account with a password.",
            errorCases = listOf(),
            examples = listOf(
                ApiHttpHandler.Example(
                    input = IdentificationAndPassword(
                        "User",
                        "email",
                        "test@test.com",
                        "password"
                    ),
                    output = Proof(
                        via = info.via,
                        property = "email",
                        strength = info.strength,
                        value = "test@test.com",
                        at = LocalDate(2002, Month.SEPTEMBER, 19).atStartOfDayIn(TimeZone.currentSystemDefault()),
                        expiresAt = Clock.System.now() + proofExpiration,
                        signature = "opaquesignaturevalue"
                    )
                )
            ),
            successCode = HttpStatus.OK,
            implementation = { input: IdentificationAndPassword ->
                val now = now()
                val subject = input.type
                val handler = serverRuntime.server.principalTypes.values.find { it.name == subject }
                    ?: run {
                        serverRuntime.reportAuthEvent(AuthEvent.ProofRejected(info, AuthEvent.ProofRejected.Reason.MalformedRequest, request = request))
                        throw BadRequestException("No subject $subject recognized")
                    }
                // Normalize BEFORE building the rate-limit key: the key must be derived from the canonical
                // identifier so that case/whitespace variants (e.g. "Bob@x.com" vs "bob@x.com ") of the same
                // account share one bucket. Keying on the raw value would let an attacker dodge the limiter
                // (and its exponential backoff) simply by varying case or whitespace.
                val normalizedValue = handler.canonicalPropertyValue(input.property, input.value)
                cache().constrainProofAttemptRate(
                    cacheKey = "password-${input.property}-${normalizedValue}",
                    method = info,
                    request = request,
                    minFailureDuration = 1.seconds,
                ) {
                    val subjectId = handler.fetchUserIdString(input.property, normalizedValue)
                        ?: run {
                            // No account resolved, so no principal to name. Recorded anyway: a run of
                            // these against different values is what enumeration looks like.
                            serverRuntime.reportAuthEvent(AuthEvent.ProofRejected(info, AuthEvent.ProofRejected.Reason.NoSuchSubject, request = request))
                            throw BadRequestException("User ID and code do not match")
                        }

                    val active = modelInfo.table().find(Condition {
                        it.subjectId.eq(subjectId) and it.subjectType.eq(subject) and active
                    }).toList()

                    val matching = active.find { input.password.checkAgainstHash(it.hash) }
                        ?: run {
                            serverRuntime.reportAuthEvent(AuthEvent.ProofCredentialRejected(
                                info,
                                AuthEvent.ProofCredentialRejected.Reason.SecretMismatch,
                                principal = subjectId,
                                request = request,
                            ))
                            throw BadRequestException("User ID and code do not match")
                        }

                    val upgradedHash = if (matching.hash.isOutdatedSecureHash()) input.password.secureHash() else null
                    modelInfo.table().updateOneById(matching._id, Modification {
                        it.lastUsedAt assign now
                        if (upgradedHash != null) it.hash assign upgradedHash
                    })

                    serverRuntime.reportAuthEvent(AuthEvent.ProofAccepted(info, principal = subjectId, request = request))
                    proofSigner.await().makeProof(
                        property = input.property,
                        value = normalizedValue,
                    )
                }
            }
        )

    context(server: ServerRuntime)
    public override suspend fun <SUBJECT : HasId<ID>, ID : Comparable<ID>> established(
        principal: PrincipalType<SUBJECT, ID>,
        subject: SUBJECT,
    ): Boolean {
        @Suppress("UNCHECKED_CAST")
        return modelInfo.table().count(Condition {
            Condition.And(
                it.subjectId eq principal.idString(subject._id),
                it.subjectType eq principal.name,
                active
            )
        }) > 0
    }
}
