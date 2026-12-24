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
    api(project(":dsp"))
    api(project(":analysis")) // music analysis for the DJ (pure Kotlin)
    api("app.cash.sqldelight:runtime:2.0.2")
    testImplementation("app.cash.sqldelight:sqlite-driver:2.0.2")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

tasks.test { useJUnit() }

// Energy calibration (C10): ./gradlew :library:calibrateEnergy -Pdir=<set> -Pout=<file.json> [-Pmanifest=<file>]
tasks.register<JavaExec>("calibrateEnergy") {
    group = "analysis"
    description = "Computes the energy calibration constants from the documented calibration set."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.fidelis.library.tools.CalibrateEnergy")
    args = listOfNotNull(project.findProperty("dir")?.toString() ?: "calibration-set", project.findProperty("out")?.toString() ?: "energy-calibration-v1.json", project.findProperty("manifest")?.toString())
}
