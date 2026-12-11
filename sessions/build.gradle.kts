
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.dokka)
    id("signing")
    alias(libs.plugins.vanniktech.maven.publish)
    alias(libs.plugins.kover)  // by Claude - coverage reporting
}

dependencies {
    api(project(":core"))
    api(project(":auth"))
    api(project(":typed"))
    api(project(":sessions-shared"))
    api(sa.database)
    api(sa.cache)

    ksp(sa.database.processor)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(sa.database.mongodb)
}

kotlin {
    explicitApi()
    compilerOptions {
        optIn.add("kotlin.time.ExperimentalTime")
        optIn.add("kotlin.uuid.ExperimentalUuidApi")
    }
    sourceSets.main {
        kotlin.srcDir("build/generated/ksp/main/kotlin")
    }
    sourceSets.test {
        kotlin.srcDir("build/generated/ksp/test/kotlin")
    }
}

mavenPublishing {
    pom { description.set("A set of tools and endpoints for managing user sessions.") }
}
// Lets RefreshTokenRotationRaceTest run against another database: -Dlightningserver.test.database=mongodb-test://
tasks.test {
    providers.systemProperty("lightningserver.test.database").orNull?.let { systemProperty("lightningserver.test.database", it) }
}
