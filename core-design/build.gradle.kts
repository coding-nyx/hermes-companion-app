plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.hermes.companion.design"
    compileSdk = 35
    defaultConfig { minSdk = 31 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}

dependencies {
    api(project(":core-model"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    debugImplementation(libs.compose.ui.tooling)
    testImplementation(libs.junit)
}

// SymbolPathsTest scans every module's UI sources for symbol names, so those sources are test inputs.
tasks.withType<Test>().configureEach {
    inputs.files(fileTree(rootDir) { include("*/src/main/**/*.kt"); exclude("**/build/**", "third_party/**") })
        .withPropertyName("symbolCallSites").withPathSensitivity(PathSensitivity.RELATIVE)
}
