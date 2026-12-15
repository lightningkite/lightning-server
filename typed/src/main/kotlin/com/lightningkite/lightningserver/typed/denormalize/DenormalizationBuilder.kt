package com.lightningkite.lightningserver.typed.denormalize

import com.lightningkite.lightningserver.typed.ModelInfo
import com.lightningkite.services.database.HasId
import com.lightningkite.services.database.optics.IdentityLens
import com.lightningkite.services.database.optics.Lens
import com.lightningkite.services.database.optics.Optic


/**
 * Internal builder for defining denormalization rules on a model.
 * Used as the receiver in the `denormalizations` lambda of [modelInfoWithDeno].
 */
@DenormalizationBuilder.DenormalizationDsl
public class DenormalizationBuilder<Model : Any> {
    /**
     * DSL marker to prevent scope confusion in nested denormalization builder lambdas.
     */
    @DslMarker
    public annotation class DenormalizationDsl


    /**
     * The receiver of [denormalizes] for a non-null reference.
     *
     * `watch` keeps a field in sync with the referenced model. `snapshot` copies it when the reference is set and
     * ignores later changes to the referenced model. Both have an infix form copying one field and a block form
     * calculating the value.
     */
    @DenormalizationDsl
    public class RequiredRefBuilder<Model : Any, Referenced : HasId<RID>, RID : Comparable<RID>>(
        public val reference: Optic<Model, RID>,
        public val info: ModelInfo<*, Referenced, RID>,
    ) {
        private val list = ArrayList<Denormalization.Calculation<Model, Referenced, Referenced, *>>()

        internal fun register(calculation: Denormalization.Calculation<Model, Referenced, Referenced, *>) {
            calculation.dependencies.forEach(::requireSourceOfTruth)
            requireMarkedDenormalized(calculation.target)
            requireInsideNullableParents(calculation.target, reference)
            list.add(calculation)
        }

        public fun build(): Denormalization.RequiredRef<Model, Referenced, RID> = Denormalization.RequiredRef(reference, info, list)
    }

    /**
     * The receiver of [denormalizes] for a reference that may be `null`.
     *
     * Works like [RequiredRefBuilder], except that calculations receive `null` while the reference is unset.
     */
    @DenormalizationDsl
    public class OptionalRefBuilder<Model : Any, Referenced : HasId<RID>, RID : Comparable<RID>>(
        public val reference: Optic<Model, RID?>,
        public val info: ModelInfo<*, Referenced, RID>,
    ) {
        private val list = ArrayList<Denormalization.Calculation<Model, Referenced, Referenced?, *>>()

        internal fun register(calculation: Denormalization.Calculation<Model, Referenced, Referenced?, *>) {
            calculation.dependencies.forEach(::requireSourceOfTruth)
            requireMarkedDenormalized(calculation.target)
            requireInsideNullableParents(calculation.target, reference)
            list.add(calculation)
        }

        public fun build(): Denormalization.OptionalRef<Model, Referenced, RID> = Denormalization.OptionalRef(reference, info, list)
    }

    @PublishedApi
    internal val denormalizations: ArrayList<Denormalization<Model, *, *, *>> = ArrayList()

    /**
     * Register a required (non-nullable) reference denormalization.
     * Called by the [denormalizes] extension function.
     */
    @PublishedApi
    internal inline fun <Ref : HasId<RID>, RID : Comparable<RID>> addRequiredRef(
        reference: Optic<Model, RID>,
        info: ModelInfo<*, Ref, RID>,
        build: RequiredRefBuilder<Model, Ref, RID>.(Lens<Ref, Ref>) -> Unit,
    ) {
        denormalizations.add(
            RequiredRefBuilder(reference, info)
                .apply { build(IdentityLens(info.serializer)) }
                .build()
        )
    }

    /**
     * Register an optional (nullable) reference denormalization.
     * Called by the [denormalizes] extension function for nullable references.
     */
    @PublishedApi
    internal inline fun <Ref : HasId<RID>, RID : Comparable<RID>> addOptionalRef(
        reference: Optic<Model, RID?>,
        info: ModelInfo<*, Ref, RID>,
        build: OptionalRefBuilder<Model, Ref, RID>.(Optic<Ref, Ref>) -> Unit,
    ) {
        denormalizations.add(
            OptionalRefBuilder(reference, info)
                .apply { build(IdentityLens(info.serializer)) }
                .build()
        )
    }
}

// TODO: Api Recommendations
// Claude:
// - Shrink the public surface before release: build() and the builders' reference/info can be internal.
// - requireSourceOfTruth only sees declared dependencies; a watch/snapshot block can still read a @Denormalized field unnoticed.
