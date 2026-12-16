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
        versionName = "3.0.$runNumber"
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
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("com.google.mlkit:image-labeling:17.0.9")
    implementation("androidx.media3:media3-transformer:1.3.1")
    implementation("androidx.media3:media3-common:1.3.1")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
}
