plugins {
    id("org.jetbrains.kotlin.jvm")
    id("app.cash.sqldelight")
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

sqldelight {
    databases {
        create("LibraryDatabase") {
            packageName.set("com.fidelis.library.db")
            dialect("app.cash.sqldelight:sqlite-3-38-dialect:2.0.2")
            schemaOutputDirectory.set(file("src/main/sqldelight/databases"))
            verifyMigrations.set(true)
        }
    }
}

dependencies {
    api(project(":codec-flac"))
    api("app.cash.sqldelight:runtime:2.0.2")
    testImplementation("app.cash.sqldelight:sqlite-driver:2.0.2")
    testImplementation(kotlin("test"))
    testImplementation(project(":dsp"))
    testImplementation("junit:junit:4.13.2")
}

tasks.test { useJUnit() }
