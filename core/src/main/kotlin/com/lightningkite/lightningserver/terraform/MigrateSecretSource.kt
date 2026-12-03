package com.lightningkite.lightningserver.terraform

import com.lightningkite.services.terraform.TerraformNeed

public class MigrateSecretSource(
    public val from: SecretSource,
    public val to: PopulatableSecretSource
): PopulatableSecretSource {
    override val name: String get() = to.name

    override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? {
        return to.getBoxed(need) ?: run {
            val secret = from.getBoxed(need) ?: return null
            to.set(need, secret.value)
            secret
        }
    }

    override fun <T> set(need: TerraformNeed<T>, value: T) {
        to.set(need, value)
    }

    override fun <T> prompt(need: TerraformNeed<T>): T {
        return to.prompt(need)
    }

    public fun migrate(need: TerraformNeed<*>) {
        getBoxed(need)
    }
    public fun migrate(needs: Collection<TerraformNeed<*>>) {
        needs.forEach { migrate(it) }
    }
}