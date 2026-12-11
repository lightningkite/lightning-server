//rootProject.name = "lightning-server"
//
pluginManagement {
    repositories {
        mavenLocal()
        google()
        gradlePluginPortal()
        mavenCentral()
        maven { url = uri("https://maven.pkg.jetbrains.space/public/p/kotlinx-html/maven") }
        maven { url = uri("https://maven.pkg.jetbrains.space/public/p/ktor/eap") }
        maven(url = "https://s01.oss.sonatype.org/content/repositories/snapshots/")
        maven(url = "https://s01.oss.sonatype.org/content/repositories/releases/")
    }
}

include(":core")
include(":core-shared")

include(":typed")
include(":typed-shared")

include(":audit")
include(":audit-shared")

include(":auth")
include(":auth-shared")

include(":files")
include(":files-shared")

include(":media")
include(":media-shared")

include(":sessions")
include(":sessions-shared")
include(":sessions-email")
include(":sessions-oauth")
include(":sessions-oauth-shared")
include(":sessions-sms")
include(":sessions-totp")
include(":sessions-webauthn")

include(":notifications")
include(":notifications-shared")

include(":engine-local")
include(":engine-ktor")
include(":engine-aws-serverless")
include(":engine-netty")
include(":engine-jdk-server")
include(":deploy-aws-ec2")

include(":ratelimit")
include(":fixtures")

include(":secret-source-aws")

include(":load-test")
include(":engine-benchmark")

include(":demo")

include(":docs-guide")

dependencyResolutionManagement {
    repositories {
        mavenLocal()
        maven("https://lightningkite-maven.s3.us-west-2.amazonaws.com")
    }
    versionCatalogs {
        create("cli") { from("com.lightningkite.stack:kotliner-cli-catalog:1000.0.0") }
        create("sa") { from("com.lightningkite.stack:service-abstractions-catalog:1002.0.1") }
    }
}
