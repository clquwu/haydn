plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "chat.haydn.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "chat.haydn.app"
        // API 28+ is required by org.coppice.client.CoppiceKeyStore (SealedKeyStore).
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-p0"
    }

    sourceSets {
        getByName("main") {
            jniLibs.directories.add("../shared/src/androidMain/jniLibs")
        }
    }

    buildFeatures {
        compose = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "../../core/vendor/coppice-client/mobile/android/consumer-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":designSystem"))
    implementation(project(":shared"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.fragment:fragment-ktx:1.8.6")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
}
