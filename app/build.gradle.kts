plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.sahl.files"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.sahl.files"
        minSdk = 30            // Android 11+: all-files access, BiometricPrompt with PIN fallback
        targetSdk = 35
        // GitHub Actions run number becomes the version, so every release is newer
        // Default strictly above latest GitHub Release (v1.39 -> v1.40)
        val run = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 40).coerceAtLeast(40)
        versionCode = run
        versionName = "1.$run"
    }
    // Release key comes from GitHub secrets (never stored in the repo)
    val ks = System.getenv("KEYSTORE_FILE")
    signingConfigs {
        if (ks != null) create("sahl") {
            storeFile = file(ks)
            storePassword = System.getenv("KEYSTORE_PASS")
            keyAlias = "sahl"
            keyPassword = System.getenv("KEYSTORE_PASS")
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (ks != null) signingConfig = signingConfigs.getByName("sahl")
        }
    }
    buildFeatures { buildConfig = true }
    lint { checkReleaseBuilds = true; abortOnError = false }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.core:core:1.12.0")   // FileProvider
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")   // pull to refresh
    implementation("dev.rikka.shizuku:api:13.1.5")        // Shizuku: clear app caches, reach Android/data (no root)
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("net.lingala.zip4j:zip4j:2.11.5")
    implementation("org.apache.commons:commons-compress:1.26.2")
    implementation("org.tukaani:xz:1.9")
    implementation("com.github.junrar:junrar:7.5.5")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
