plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin {
    jvm()

    android {
        namespace = "chat.haydn.shared"
        compileSdk { version = release(37) { minorApiLevel = 0 } }
        minSdk = 28

        withHostTestBuilder {}
    }

    sourceSets {
        commonMain.dependencies {
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
        }
        androidMain {
            kotlin.srcDir("../../core/vendor/coppice-client/mobile/android/src/main/kotlin")
            dependencies {
                api("io.github.webrtc-sdk:android:150.7871.10")
            }
        }
    }
}
