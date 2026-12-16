plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.cmfcompanion"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.cmfcompanion"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildFeatures {
        compose = true
    }
    // Apps that ship inside the APK; see the bundledApps task below.
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/bundledApps"))
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":runtime"))
    implementation(project(":faces"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.kotlin.test)
}

// Registered last: realizing preBuild earlier configures the Kotlin tasks before the
// kotlin {} block runs, and Gradle then sees Java 17 against Kotlin 21.
/** The web store apps, our own apps (companion/apps) and the alive test, as assets/apps/<name>.js. */
val bundledApps = tasks.register<Sync>("bundledApps") {
    from(rootProject.file("../web/public/apps")) { include("*.js") }
    from(rootProject.file("apps")) { include("*.js") }
    from(rootProject.file("../custom/companion-spike")) { include("alive-test.js") }
    into(layout.buildDirectory.dir("generated/bundledApps/apps"))
}
tasks.named("preBuild") { dependsOn(bundledApps) }
