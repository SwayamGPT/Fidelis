plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

// The optional DJ model (spec R3, §14–§15, C12, C13): schemas, parser, grammars, constraints, catalogue,
// download, admission, the model-host client, ideas and intros. The model's output is data, never code.
dependencies {
    api(project(":dj"))
    testImplementation("app.cash.sqldelight:sqlite-driver:2.0.2")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    useJUnit()
    maxHeapSize = "1g"
    // The model host built from native/model-host (CI builds it; locally: -Dfidelis.modelHost=<path>).
    (System.getProperty("fidelis.modelHost") ?: System.getenv("FIDELIS_MODEL_HOST"))?.let { systemProperty("fidelis.modelHost", it) }
    System.getenv("FIDELIS_REQUIRE_HOST")?.let { environment("FIDELIS_REQUIRE_HOST", it) }
    System.getenv("FIDELIS_REAL_MODEL")?.let { environment("FIDELIS_REAL_MODEL", it) }
    testLogging { events("passed", "skipped", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
