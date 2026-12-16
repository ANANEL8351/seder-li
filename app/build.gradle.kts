plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val runNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "com.hananel.sederli"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.hananel.sederli"
        minSdk = 30
        targetSdk = 34
        versionCode = runNumber
        versionName = "1.0.$runNumber"
    }
    signingConfigs {
        create("rel") {
            storeFile = file("release.p12")
            storePassword = "sederli123"
            keyAlias = "sederli"
            keyPassword = "sederli123"
            storeType = "pkcs12"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("rel")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("com.google.mlkit:image-labeling:17.0.9")
}
