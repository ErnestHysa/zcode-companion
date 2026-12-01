import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

// §40.1 features/tasks — task list, workspace grouping, connection chrome entry.
// INV-2/INV-6: this module NEVER imports core:transport — it observes the
// domain-mirror ConnectionPhase through its port (implemented by :app).
android {
    namespace = "com.zcode.android.features.tasks"
    compileSdk = 37
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Phase 4B: the phone-shaped Robolectric device (w411dp-h891dp) + the editor's
        // compose pins exceed Gradle's 512 MB default test-worker heap (OOM cascaded
        // through the fork). One worker, 1.5 GB — fits the 8 GB machine beside the daemon.
        unitTests.all { test -> test.maxHeapSize = "1536m" }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // B3-chrome (gaps-and-polish 2C): M3 TopAppBar scroll behaviors are still
        // @ExperimentalMaterial3Api — opted in module-wide, as every M3 app does.
        freeCompilerArgs.add("-opt-in=androidx.compose.material3.ExperimentalMaterial3Api")
        freeCompilerArgs.add("-opt-in=androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi")
    }
}

dependencies {
    // E6-lint (gaps-and-polish 2A): Compose lint discipline runs over this module.
    lintChecks(libs.compose.lint.checks)
    api(project(":core:common"))
    api(project(":domain"))
    implementation(project(":core:ui"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.activity.compose)
    implementation(libs.compose.animation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    implementation(libs.compose.material.icons)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.compose.ui.test.junit4)
    testDebugImplementation(libs.compose.ui.test.manifest)
}
