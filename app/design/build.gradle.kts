// Fidelis Design System: tokens, palettes, contrast and theme preferences shared by the
// Android and Windows apps. Pure Kotlin on purpose: no Compose, Android, AWT, JNA or audio code
// (DesignBoundaryTest enforces this), so both renderers read the same definitions.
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

dependencies {
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    useJUnit()
    // The boundary and UI-guard tests read the apps' sources: re-run when they change.
    inputs.dir("../android-app/src/main/kotlin").withPropertyName("androidSources").optional()
    inputs.dir("../desktop-app/src/main/kotlin").withPropertyName("desktopSources").optional()
}
