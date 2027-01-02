import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val zenoLocal = Properties().apply {
    val cfg = rootProject.file("local.properties")
    if (cfg.isFile) cfg.inputStream().use { load(it) }
}
fun zenoCfg(name: String): String =
    (zenoLocal.getProperty(name) ?: System.getenv(name) ?: "")
        .replace("\\", "\\\\").replace("\"", "\\\"")
val supabaseUrl = zenoCfg("SUPABASE_URL")
val supabaseAnonKey = zenoCfg("SUPABASE_ANON_KEY")
val releaseBuild = gradle.startParameter.taskNames.any {
    it.contains("Release", ignoreCase = true) || it.contains("assembleRelease", ignoreCase = true)
}
if (releaseBuild && (supabaseUrl.isBlank() || supabaseAnonKey.isBlank() ||
        supabaseUrl.contains("YOUR_PROJECT") || supabaseAnonKey.contains("YOUR_SUPABASE"))) {
    throw GradleException("Build release bloccata: configura SUPABASE_URL e SUPABASE_ANON_KEY.")
}

android {
    namespace = "app.zeno.studio"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.zeno.studio"
        minSdk = 26
        targetSdk = 34
        versionCode = 40
        versionName = "0.40.0"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        buildConfigField("String", "SUPABASE_URL", "\"$supabaseUrl\"")
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"$supabaseAnonKey\"")
    }
    signingConfigs {
        create("stableDebug") {
            storeFile = file("../ci/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("stableDebug") }
        debug { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("stableDebug") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
    testOptions {
        unitTests {
            isReturnDefaultValues = true
            // JUnit 5 (Jupiter) for the sync merge rules; Vintage keeps the
            // existing JUnit 4 tests running on the same platform.
            all { it.useJUnitPlatform() }
        }
    }
}
dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
    implementation("de.sciss:jump3r:1.0.5")
}
