package com.lightningkite.lightningserver.typed.denormalize

import com.lightningkite.lightningserver.BadRequestException
import com.lightningkite.lightningserver.auth.AuthRequirement
import com.lightningkite.lightningserver.auth.Subscope
import com.lightningkite.lightningserver.definition.Runtime
import com.lightningkite.lightningserver.definition.StartupTask
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.typed.AuthAccess
import com.lightningkite.lightningserver.serialization.serializerOrContextual
import com.lightningkite.lightningserver.typed.ModelInfo
import com.lightningkite.lightningserver.typed.explicitModelInfo
import com.lightningkite.lightningserver.typed.modelInfo
import com.lightningkite.services.database.HasId
import com.lightningkite.services.database.Table
import com.lightningkite.services.database.optics.IdentityLens
import com.lightningkite.services.database.optics.Lens
import com.lightningkite.lightningserver.typed.getOrBadRequest
import com.lightningkite.services.database.Condition
import com.lightningkite.services.database.Database
import com.lightningkite.services.database.EntryChange
import com.lightningkite.services.database.ModelPermissions
import com.lightningkite.services.database.Modification
import com.lightningkite.services.database.UpdateRestrictions
import com.lightningkite.services.database.vet
import com.lightningkite.services.database.projection
import com.lightningkite.services.database.interceptChange
import com.lightningkite.services.database.interceptModification
import kotlinx.serialization.KSerializer
import java.util.concurrent.atomic.AtomicBoolean

public interface ModelInfoWithDeno<USER : HasId<*>?, T : HasId<ID>, ID : Comparable<ID>> : ModelInfo<USER, T, ID> {
    public val denormalizations: List<Denormalization<T, *, *, *>>

    /**
     * Returns [baseTable] with this model's [denormalizations] applied, so a write that changes a reference also
     * recalculates the fields denormalized from it.
     *
     * Like [baseTable], writes through this table skip permissions and signals.
     */
    context(server: ServerRuntime)
    public fun baseTableWithDenormalizations(): Table<T>
}

/**
 * Creates a [ModelInfo] like [modelInfo] whose table also copies data from the models it references.
 *
 * Each denormalization is declared on a reference field with `denormalizes`, and each field it writes (a copy) with
 * `watch` or `snapshot`:
 * - On create and replace, it fetches the referenced model and calculates the copies.
 * - On a modification that assigns the reference, it recalculates them. Changing a reference any other way, such as
 *   `coerceAtMost` on an id, throws a [BadRequestException].
 * - With `watch`, a change to the referenced model updates every model that references it. With `snapshot`, it doesn't.
 *
 * Denormalizations read from the source of truth only. Reading a field the referenced model marks `@Denormalized`
 * throws when the denormalizations are built. To reach a model two references away, denormalize the intermediate
 * reference onto this model and denormalize from that:
 * ```kotlin
 * a.b.denormalizes(B.info) { b -> a.c watch b.c }
 * a.c.denormalizes(C.info) { c -> a.cName watch c.name }
 * ```
 *
 * Copies must be marked `@Denormalized` and sit inside every nullable value that holds their reference; both are
 * checked when the denormalizations are built. A `@Denormalized` field no denormalization writes, such as a total the
 * app's own hooks maintain, is left alone.
 *
 * The copies belong to the server, so they need no `cannotBeModified()`:
 * - A caller's modification that writes a copy throws a [BadRequestException], unless it also assigns the reference
 *   the copy comes from, in which case the recalculated value is stored.
 * - Values a caller sends in a copy on create, replace or upsert are replaced by the recalculated ones, so a client can
 *   send back a row it read.
 * - [permissions] judge the recalculated values: create rules, and `requires` or `mustBe` update restrictions on a copy,
 *   see what will be stored. A `cannotBeModified()` on a copy is ignored, since it would refuse every reference change.
 *
 * The copies are calculated once per write: for callers, after [prePermissionsForUser] and before the permission
 * check; for system access, after [systemAccess]. A reference that [postPermissionsForUser],
 * [log] or [signals] sets is therefore not followed, and its copies keep the values calculated from the reference the
 * write came in with. Set references in [prePermissionsForUser] instead.
 *
 * The caller chooses the reference, so a copy shows the referenced model's value to anyone who can read this model.
 * To limit what a caller may reference, copy the field that scopes access (such as the referenced model's owner) onto
 * this model, and test that copy in this model's `create` rule and in a `mustBe` update restriction on it.
 *
 * Example:
 * ```kotlin
 * val announcementInfo = Server.database.modelInfoWithDeno<User, Announcement, Announcement.ID>(
 *     auth = UserAuth.require(),
 *     tableName = "Announcement",
 *     permissions = { permissions(auth) },
 * ) { announcement ->
 *     announcement.course.denormalizes(CourseEndpoints.info) { course ->
 *         // Kept in sync: updates whenever Course.providerName changes
 *         announcement.courseProvider watch course.providerName
 *
 *         // Copied when announcement.course is set; later changes to the course are not copied
 *         announcement.courseTitle snapshot course.title
 *
 *         // Calculated: recalculated whenever Course.title or Course.code changes
 *         announcement.courseLabel.watch(course.title, course.code) { "${it.title} (${it.code})" }
 *     }
 * }
 * ```
 */
context(builder: ServerBuilder)
public inline fun <reified USER : HasId<*>?, reified T : HasId<ID>, reified ID : Comparable<ID>> Runtime<Database>.modelInfoWithDeno(
    auth: AuthRequirement<USER>,
    tableName: String,
    subscope: Subscope? = Subscope(tableName.lowercase()),
    noinline signals: context(ServerRuntime) (Table<T>) -> Table<T> = { it },
    noinline log: context(ServerRuntime) AuthAccess<USER>?.(Table<T>) -> Table<T> = { it },
    noinline systemAccess: context(ServerRuntime) (Table<T>) -> Table<T> = { it },
    noinline postPermissionsForUser: suspend context(ServerRuntime) AuthAccess<USER>.(Table<T>) -> Table<T> = { it },
    noinline permissions: suspend context(ServerRuntime) AuthAccess<USER>.() -> ModelPermissions<T>,
    noinline prePermissionsForUser: suspend context(ServerRuntime) AuthAccess<USER>.(Table<T>) -> Table<T> = { it },
    noinline denormalizations: DenormalizationBuilder<T>.(Lens<T, T>) -> Unit,
): ModelInfoWithDeno<USER, T, ID> =
    explicitModelInfoWithDeno(
        auth = auth,
        serializer = serializerOrContextual<T>(),
        idSerializer = serializerOrContextual<ID>(),
        tableName = tableName,
        subscope = subscope,
        signals = signals,
        log = log,
        systemAccess = systemAccess,
        postPermissionsForUser = postPermissionsForUser,
        permissions = permissions,
        prePermissionsForUser = prePermissionsForUser,
        denormalizations = denormalizations,
    )

/** Creates a [ModelInfoWithDeno] like [modelInfoWithDeno], using the given [serializer] and [idSerializer]. */
context(builder: ServerBuilder)
public fun <USER : HasId<*>?, T : HasId<ID>, ID : Comparable<ID>> Runtime<Database>.explicitModelInfoWithDeno(
    auth: AuthRequirement<USER>,
    serializer: KSerializer<T>,
    idSerializer: KSerializer<ID>,
    tableName: String,
    subscope: Subscope? = Subscope(tableName.lowercase()),
    signals: context(ServerRuntime) (Table<T>) -> Table<T> = { it },
    log: context(ServerRuntime) AuthAccess<USER>?.(Table<T>) -> Table<T> = { it },
    systemAccess: context(ServerRuntime) (Table<T>) -> Table<T> = { it },
    postPermissionsForUser: suspend context(ServerRuntime) AuthAccess<USER>.(Table<T>) -> Table<T> = { it },
    permissions: suspend context(ServerRuntime) AuthAccess<USER>.() -> ModelPermissions<T>,
    prePermissionsForUser: suspend context(ServerRuntime) AuthAccess<USER>.(Table<T>) -> Table<T> = { it },
    denormalizations: DenormalizationBuilder<T>.(Lens<T, T>) -> Unit,
): ModelInfoWithDeno<USER, T, ID> {
    // Claude: lazy so that models can reference each other's ModelInfo regardless of declaration order.
    val built = lazy { DenormalizationBuilder<T>().apply { denormalizations(IdentityLens(serializer)) }.denormalizations }
    val copies by lazy { built.value.flatMap { deno -> deno.calculations.map { it.target } } }
    val info = explicitModelInfo(
        auth = auth,
        serializer = serializer,
        idSerializer = idSerializer,
        tableName = tableName,
        subscope = subscope,
        signals = signals,
        log = log,
        // Claude: table() and table(auth) share nothing above signals, so each gets one denormalizing layer, which
        // fetches each referenced row once.
        systemAccess = { table -> systemAccess(table.denormalizing(built.value)) },
        postPermissionsForUser = postPermissionsForUser,
        permissions = {
            val rules = permissions()
            // Claude: only the server writes copies (the caller's writes are refused before permissions), so a rule
            // forbidding every write to one would refuse every change of its reference.  Whitelist mode needs a rule
            // to allow those writes at all.  Conditional rules on copies stay, judging the calculated values.
            rules.copy(updateRestrictions = rules.updateRestrictions.copy(
                fields = rules.updateRestrictions.fields.map { rule ->
                    val onACopy = copies.any { it.fields == rule.property.fields }
                    if (onACopy && rule.requires == Condition.Never) rule.copy(requires = Condition.Always) else rule
                } + copies.map { UpdateRestrictions.Part(it, requires = Condition.Always, limitedTo = Condition.Always) }
            ))
        },
        // Claude: outside permissions, so they judge the copies that will be stored instead of the caller's.
        prePermissionsForUser = { table ->
            prePermissionsForUser(table
                .denormalizing(built.value)
                .interceptModification { callerModification ->
                    for (deno in built.value) {
                        var assignsReference = false
                        callerModification.vet(deno.reference) { assignsReference = true }
                        for (calculation in deno.calculations) {
                            if (!assignsReference && callerModification.projection(calculation.target) != null)
                                throw BadRequestException("${calculation.target} is copied from another record, so it can't be written directly.")
                        }
                    }
                    callerModification
                })
        },
    )
    val modelInfo = object : ModelInfoWithDeno<USER, T, ID>, ModelInfo<USER, T, ID> by info {
        override val denormalizations: List<Denormalization<T, *, *, *>> by built

        context(server: ServerRuntime)
        override fun baseTableWithDenormalizations(): Table<T> = baseTable().denormalizing(built.value)
    }

    val listening = AtomicBoolean(false)
    with(builder) {
        path.path("$tableName-deno") bind StartupTask {
            // Claude: listeners live on the ModelInfo, which can outlive the engine, so a second engine in the same process (as in tests) must not add them again.
            if (!listening.compareAndSet(false, true)) return@StartupTask
            for (d in modelInfo.denormalizations) {
                if (!d.watchesReferencedModel) continue
                when (d) {
                    is Denormalization.RequiredRef<T, *, *> -> d.listenForDenormalizations { modelInfo.baseTableWithDenormalizations() }
                    is Denormalization.OptionalRef<T, *, *> -> d.listenForDenormalizations { modelInfo.baseTableWithDenormalizations() }
                }
            }
        }
    }
    return modelInfo
}

context(_: ServerRuntime)
private fun <T : Any> Table<T>.denormalizing(denormalizations: List<Denormalization<T, *, *, *>>): Table<T> {
    suspend fun withCopies(modification: Modification<T>): Modification<T> =
        denormalizations.copiesFor(modification)?.let { Modification.Chain(listOf(modification, it)) } ?: modification

    val denormalized = interceptChange { withCopies(it) }
    // Claude: interceptChange calculates an upsert's copies twice, for its modification and for the model it inserts.
    // A REST upsert's modification assigns that model, so its copies serve both.
    return object : Table<T> by denormalized {
        override suspend fun upsertOne(condition: Condition<T>, modification: Modification<T>, model: T): EntryChange<T> {
            val changed = withCopies(modification)
            val created = if (modification == Modification.Assign(model)) changed(model) else withCopies(Modification.Assign(model))(model)
            return this@denormalizing.upsertOne(condition, changed, created)
        }

        override suspend fun upsertOneIgnoringResult(condition: Condition<T>, modification: Modification<T>, model: T): Boolean {
            val changed = withCopies(modification)
            val created = if (modification == Modification.Assign(model)) changed(model) else withCopies(Modification.Assign(model))(model)
            return this@denormalizing.upsertOneIgnoringResult(condition, changed, created)
        }
    }
}

/** The modification recalculating the copies of every reference [modification] assigns, or `null` if it assigns none. */
context(_: ServerRuntime)
private suspend fun <T : Any> List<Denormalization<T, *, *, *>>.copiesFor(modification: Modification<T>): Modification<T>? {
    val copies = ArrayList<Modification<T>>()
    for (deno in this) {
        // Claude: later denormalizations read the references earlier ones copy.
        val soFar = Modification.Chain(listOf(modification) + copies)
        copies += when (deno) {
            is Denormalization.RequiredRef<T, *, *> -> deno.copiesFor(soFar)
            is Denormalization.OptionalRef<T, *, *> -> deno.copiesFor(soFar)
        } ?: continue
    }
    return if (copies.isEmpty()) null else Modification.Chain(copies)
}

context(_: ServerRuntime)
private suspend fun <Model : Any, Referenced : HasId<RID>, RID : Comparable<RID>> Denormalization.RequiredRef<Model, Referenced, RID>.copiesFor(
    modification: Modification<Model>,
): Modification<Model>? {
    var newReference: RID? = null
    modification.vet(reference) {
        if (it !is Modification.Assign) throw BadRequestException("$reference can only be changed by assigning it, so the fields copied through it are recalculated.")
        newReference = it.value
    }
    val id = newReference ?: return null
    return setDenormalizations(info.table().getOrBadRequest(id))
}

context(_: ServerRuntime)
private suspend fun <Model : Any, Referenced : HasId<RID>, RID : Comparable<RID>> Denormalization.OptionalRef<Model, Referenced, RID>.copiesFor(
    modification: Modification<Model>,
): Modification<Model>? {
    var assigned = false
    var newReference: RID? = null
    modification.vet(reference) {
        if (it !is Modification.Assign) throw BadRequestException("$reference can only be changed by assigning it, so the fields copied through it are recalculated.")
        assigned = true
        newReference = it.value
    }
    if (!assigned) return null
    return setDenormalizations(newReference?.let { info.table().getOrBadRequest(it) })
}

private fun <Model : Any, Ref : HasId<RID>, RID : Comparable<RID>> Denormalization.RequiredRef<Model, Ref, RID>.listenForDenormalizations(
    table: context(ServerRuntime) () -> Table<Model>,
) {
    info.registerChangeListener { changes ->
        for ((old, new) in changes.changes) {
            if (old == null || new == null) continue
            val mod = updateDenormalizations(old, new)
            if (!mod.isNothing) table().updateManyIgnoringResult(reference.mapCondition(Condition.Equal(old._id)), mod)
        }
    }
}

private fun <Model : Any, Ref : HasId<RID>, RID : Comparable<RID>> Denormalization.OptionalRef<Model, Ref, RID>.listenForDenormalizations(
    table: context(ServerRuntime) () -> Table<Model>,
) {
    info.registerChangeListener { changes ->
        for ((old, new) in changes.changes) {
            if (old == null) continue
            val mod = updateDenormalizations(old, new)
            val removeRef = if (new == null) reference.mapModification(Modification.Assign(null)) else null
            if (!mod.isNothing || removeRef != null) table().updateManyIgnoringResult(
                reference.mapCondition(Condition.Equal(old._id)),
                Modification.Chain(listOfNotNull(removeRef, mod))
            )
        }
    }
}

// TODO: Api Recommendations
// Claude:
// - Deleting a row that a required reference points to leaves the referencing rows pointing at nothing with stale values. Pick an explicit policy: block, cascade, or document.
// - Listener updates run inside the request that changed the referenced row. Dispatch them as a Task so a popular row's change doesn't slow or partially fail that request, and so they can retry.
// - Nothing ensures reference fields are indexed; every listener write is updateMany(reference == id). Declare the index, or check for one at startup.
// - insertMany fetches the referenced row once per row per denormalization; fetch each distinct id once.
// - Document that writes skipping ModelInfo.table() (baseTable(), migrations, other services) never propagate, and that a row created while its reference is changing can keep the old value; refresh is the repair for both.
// - Names: spell out "Deno" (ModelInfoWithDeno, modelInfoWithDeno, the "$tableName-deno" startup path), e.g. DenormalizedModelInfo.
// - Once polished, consider merging into modelInfo as a denormalizations parameter with denormalizations on ModelInfo, removing ModelInfoWithDeno.
