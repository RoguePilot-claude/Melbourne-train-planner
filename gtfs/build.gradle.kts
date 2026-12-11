plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

// Command-line check against the real timetable: see README.md.
application {
    mainClass.set("au.trainplanner.gtfs.cli.MainKt")
    applicationDefaultJvmArgs = listOf("-Xmx3g")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":routing"))
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
