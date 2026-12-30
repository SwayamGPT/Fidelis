plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api(project(":library"))
    api(project(":hub-api"))
    api(project(":soulseek"))
    api(project(":stream")) // streaming providers (Soulseek streaming)
    testImplementation(testFixtures(project(":stream")))
    testImplementation("app.cash.sqldelight:sqlite-driver:2.0.2")
    testImplementation(testFixtures(project(":soulseek")))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    useJUnit()
    // File names in any script (the Japanese duplicate test): the JVM maps them through the locale, which bare CI
    // or sandbox shells may leave unset. Android and Windows always use Unicode file names.
    environment("LC_ALL", "C.UTF-8")
}
