// Compares the standalone engines under load. Not published: it is a tool for this repository.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

dependencies {
    implementation(project(":typed"))
    implementation(project(":engine-ktor"))
    implementation(project(":engine-netty"))
    implementation(project(":engine-jdk-server"))

    // Without -Pepoll the Netty and Ktor servers use NIO, as an application that has not added
    // Netty's native transport to its own dependencies does.
    if (providers.gradleProperty("epoll").isPresent) {
        runtimeOnly("io.netty:netty-transport-native-epoll:${libs.versions.netty.get()}:linux-x86_64")
    }
}

kotlin {
    compilerOptions {
        optIn.addAll("kotlin.time.ExperimentalTime", "kotlin.uuid.ExperimentalUuidApi")
    }
}

application {
    mainClass.set("com.lightningkite.lightningserver.benchmark.EngineBenchmarkKt")
}

tasks.named<JavaExec>("run") {
    // Results and server logs are written relative to here.
    workingDir(project.rootDir)
}
