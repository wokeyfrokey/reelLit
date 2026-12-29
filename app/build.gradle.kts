import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ciVersionCode = System.getenv("CI_VERSION_CODE")?.toIntOrNull() ?: 1
val gitSha = System.getenv("GIT_SHA")?.take(7) ?: "local"

val githubProps = Properties().apply {
    val file = rootProject.file("github.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}
val githubOwner = System.getenv("GITHUB_OWNER")
    ?: githubProps.getProperty("owner")
    ?: "wokeyfrokey"
val githubRepo = System.getenv("GITHUB_REPO")
    ?: githubProps.getProperty("repo")
    ?: "reelLit"
val githubToken = System.getenv("GITHUB_TOKEN_READONLY")
    ?: githubProps.getProperty("token")
    ?: ""

android {
    namespace = "com.reellits.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.reellits.app"
        minSdk = 31
        targetSdk = 35
        versionCode = ciVersionCode
        versionName = "1.0.$ciVersionCode-$gitSha"

        buildConfigField("String", "GIT_SHA", "\"$gitSha\"")
        buildConfigField("int", "CI_VERSION_CODE", "$ciVersionCode")
        buildConfigField("String", "GITHUB_OWNER", "\"$githubOwner\"")
        buildConfigField("String", "GITHUB_REPO", "\"$githubRepo\"")
        buildConfigField("String", "GITHUB_TOKEN", "\"$githubToken\"")
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            val ksPath = System.getenv("KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
