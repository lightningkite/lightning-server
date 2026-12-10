
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.dokka)
    id("signing")
    alias(libs.plugins.vanniktech.maven.publish)
}

dependencies {
    api(project(":files"))
    api(project(":media-shared"))
    api(libs.scrimage)
    api(libs.scrimage.webp)
    api(libs.scrimage.formats)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
}


kotlin {
    explicitApi()
    compilerOptions {
        optIn.add("kotlin.time.ExperimentalTime")
        optIn.add("kotlin.uuid.ExperimentalUuidApi")
        freeCompilerArgs.add("-Xreturn-value-checker=check")
    }
}

mavenPublishing {
    pom { description.set("A set of image processing tools for LightningServer.") }
}