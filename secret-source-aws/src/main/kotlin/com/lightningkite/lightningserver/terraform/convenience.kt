package com.lightningkite.lightningserver.terraform

import software.amazon.awssdk.regions.Region

public fun standardAwsSecretSource(
    profile: String,
    region: Region,
    project: String,
    deployment: String,
): ManySecretSources = ManySecretSources(
    SecretsManagerJointSecretSource(profile, "tf/$project/$deployment", region),
    SecretsManagerJointSecretSource(profile, "tf/$project", region),
    SecretsManagerJointSecretSource(profile, "tf/organization", region),
)
