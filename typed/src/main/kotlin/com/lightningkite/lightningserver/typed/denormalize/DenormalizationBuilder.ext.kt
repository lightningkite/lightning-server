package com.lightningkite.lightningserver.typed.denormalize

import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.typed.ModelInfo
import com.lightningkite.services.database.HasId
import com.lightningkite.services.database.optics.Lens
import com.lightningkite.services.database.optics.Optic

context(builder: DenormalizationBuilder<Model>)
public inline fun <Model : Any, Ref : HasId<RID>, RID : Comparable<RID>> Optic<Model, RID>.denormalizes(
    info: ModelInfo<*, Ref, RID>,
    build: DenormalizationBuilder.RequiredRefBuilder<Model, Ref, RID>.(Lens<Ref, Ref>) -> Unit,
): Unit =
    builder.addRequiredRef(this, info, build)

@JvmName("denormalizesNullable")
context(builder: DenormalizationBuilder<Model>)
public inline fun <Model : Any, Ref : HasId<RID>, RID : Comparable<RID>> Optic<Model, RID?>.denormalizes(
    info: ModelInfo<*, Ref, RID>,
    build: DenormalizationBuilder.OptionalRefBuilder<Model, Ref, RID>.(Optic<Ref, Ref>) -> Unit,
): Unit =
    builder.addOptionalRef(this, info, build)

/**
 * Sets this field to [value] of the referenced model when the reference is set, and again whenever any of the
 * [dependencies] change on the referenced model.
 *
 * ```kotlin
 * material.collection.denormalizes(MaterialCollection.info) { collection ->
 *     material.reviewCycleEndAt.watch(collection.reviewCycle) { ReviewCycle.info.table().getOrBadRequest(it.reviewCycle).end }
 * }
 * ```
 */
context(builder: DenormalizationBuilder.RequiredRefBuilder<Model, Ref, RID>)
public fun <Model : Any, Ref : HasId<RID>, RID : Comparable<RID>, V> Optic<Model, V>.watch(
    vararg dependencies: Optic<Ref, *>,
    value: suspend context(ServerRuntime) (Ref) -> V,
): Unit = builder.register(Denormalization.Calculation(this, dependencies.toSet(), value))

/**
 * Sets this field to [value] of the referenced model whenever the reference is set, without following later changes
 * to the referenced model.
 *
 * ```kotlin
 * material.collection.denormalizes(MaterialCollection.info) {
 *     material.addedLabel.snapshot { "${it.name} (${it.code})" }
 * }
 * ```
 */
context(builder: DenormalizationBuilder.RequiredRefBuilder<Model, Ref, RID>)
public fun <Model : Any, Ref : HasId<RID>, RID : Comparable<RID>, V> Optic<Model, V>.snapshot(
    value: suspend context(ServerRuntime) (Ref) -> V,
): Unit = builder.register(Denormalization.Calculation(this, emptySet(), value))

/** Keeps this field equal to [ref] on the referenced model, updating it whenever [ref] changes. */
context(builder: DenormalizationBuilder.RequiredRefBuilder<Model, Ref, RID>)
public infix fun <Model : Any, Ref : HasId<RID>, RID : Comparable<RID>, V> Optic<Model, V>.watch(ref: Lens<Ref, out V>): Unit =
    watch(ref) { ref.get(it) }

/** Copies [ref] from the referenced model into this field whenever the reference is set, without following later changes to [ref]. */
context(builder: DenormalizationBuilder.RequiredRefBuilder<Model, Ref, RID>)
public infix fun <Model : Any, Ref : HasId<RID>, RID : Comparable<RID>, V> Optic<Model, V>.snapshot(ref: Lens<Ref, out V>) {
    requireSourceOfTruth(ref)
    snapshot { ref.get(it) }
}

/**
 * Sets this field to [value] of the referenced model, or of `null` while the reference is unset, and recalculates it
 * whenever any of the [dependencies] change on the referenced model.
 */
context(builder: DenormalizationBuilder.OptionalRefBuilder<Model, Ref, RID>)
public fun <Model : Any, Ref : HasId<RID>, RID : Comparable<RID>, V> Optic<Model, V>.watch(
    vararg dependencies: Optic<Ref, *>,
    value: suspend context(ServerRuntime) (Ref?) -> V,
): Unit = builder.register(Denormalization.Calculation(this, dependencies.toSet(), value))

/**
 * Sets this field to [value] of the referenced model, or of `null` while the reference is unset, whenever the
 * reference is set, without following later changes to the referenced model.
 */
context(builder: DenormalizationBuilder.OptionalRefBuilder<Model, Ref, RID>)
public fun <Model : Any, Ref : HasId<RID>, RID : Comparable<RID>, V> Optic<Model, V>.snapshot(
    value: suspend context(ServerRuntime) (Ref?) -> V,
): Unit = builder.register(Denormalization.Calculation(this, emptySet(), value))

/** Keeps this field equal to [ref] on the referenced model, updating it whenever [ref] changes. It is `null` while the reference is unset. */
context(builder: DenormalizationBuilder.OptionalRefBuilder<Model, Ref, RID>)
public infix fun <Model : Any, Ref : HasId<RID>, RID : Comparable<RID>, V> Optic<Model, V?>.watch(ref: Optic<Ref, out V?>): Unit =
    watch(ref) { it?.let(ref::get) }

/** Copies [ref] from the referenced model into this field whenever the reference is set, without following later changes to [ref]. It is `null` while the reference is unset. */
context(builder: DenormalizationBuilder.OptionalRefBuilder<Model, Ref, RID>)
public infix fun <Model : Any, Ref : HasId<RID>, RID : Comparable<RID>, V> Optic<Model, V?>.snapshot(ref: Optic<Ref, out V?>) {
    requireSourceOfTruth(ref)
    snapshot { it?.let(ref::get) }
}
