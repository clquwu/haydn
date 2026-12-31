plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Updates from our own servers. Without a key, or with -Phaydn.updater=false for a store build, the app has no updater.
val releaseKey = providers.gradleProperty("haydn.releaseKey").getOrElse("")
    .takeIf { providers.gradleProperty("haydn.updater").getOrElse("true") != "false" }.orEmpty()
val releaseServers = providers.gradleProperty("haydn.releaseServers").getOrElse("")

android {
    namespace = "chat.haydn.app"
    compileSdk { version = release(37) { minorApiLevel = 0 } }

    defaultConfig {
        applicationId = "chat.haydn.app"
        // API 28+ is required by org.coppice.client.CoppiceKeyStore (SealedKeyStore).
        minSdk = 28
        targetSdk = 36
        // Coppice is only built for these phones. Without this, others could install an app that can't start.
        ndk { abiFilters += "arm64-v8a" }
        versionCode = providers.gradleProperty("haydn.versionCode").getOrElse("1").toInt()
        versionName = providers.gradleProperty("haydn.version").getOrElse("0.1.0")
        buildConfigField("String", "RELEASE_KEY", "\"$releaseKey\"")
        buildConfigField("String", "RELEASE_SERVERS", "\"$releaseServers\"")
        // Public keys of the people who sign the list of servers, separated by commas. Most of them have to sign.
        // The list itself is servers.json in the folder haydn.serverList, see release/release.sh.
        buildConfigField("String", "LIST_KEYS", "\"${providers.gradleProperty("haydn.listKeys").getOrElse("")}\"")
        // The one server that gets crash reports, and others that pass them on. Without it, the app has nothing about them.
        val crashServer = providers.gradleProperty("haydn.crashServer").getOrElse("").trim().trimEnd('/')
        val forwarders = providers.gradleProperty("haydn.crashForwarders").getOrElse(releaseServers).split(',').map { it.trim().trimEnd('/') }
        buildConfigField("String", "CRASH_SERVER", "\"$crashServer\"")
        buildConfigField("String", "CRASH_FORWARDERS", "\"${forwarders.filter { it.isNotEmpty() && it != crashServer }.joinToString(",")}\"")
        // Link to Haydn's own Space. Whoever sets up a new account joins it, unless they turn that off.
        buildConfigField("String", "HAYDN_SPACE", "\"${providers.gradleProperty("haydn.space").getOrElse("")}\"")
        // Not in the first version. For tests: -Phaydn.linkedBrowser=true
        buildConfigField("boolean", "LINKED_BROWSER", providers.gradleProperty("haydn.linkedBrowser").getOrElse("false").toBoolean().toString())
        manifestPlaceholders["appName"] = "Haydn"
        manifestPlaceholders["installPermission"] =
            if (releaseKey.isEmpty()) "android.permission.INTERNET" else "android.permission.REQUEST_INSTALL_PACKAGES"
    }

    sourceSets {
        getByName("main") {
            jniLibs.directories.add("../shared/src/androidMain/jniLibs")
            providers.gradleProperty("haydn.serverList").orNull?.let { assets.directories.add(it) }
        }
    }

    testOptions { unitTests.isReturnDefaultValues = true }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    val shrinkRules = arrayOf(
        getDefaultProguardFile("proguard-android-optimize.txt"),
        "proguard-rules.pro",
        "../../core/vendor/coppice-client/mobile/android/consumer-rules.pro",
    )
    buildTypes {
        // For emulators on other computers, once core/scripts has built all libraries for them.
        val forX86 = listOf("libcoppice_mobile.so", "libcoppice_mobile_jni.so", "libhaydn_quil_delivery.so")
        if (forX86.all { file("../shared/src/androidMain/jniLibs/x86_64/$it").isFile }) debug { ndk { abiFilters += "x86_64" } }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(*shrinkRules)
        }
        // -Phaydn.testCopy=true: for a phone that already has Haydn. It is installed next to it, with its own data.
        if (providers.gradleProperty("haydn.testCopy").getOrElse("false").toBoolean()) debug {
            applicationIdSuffix = ".test"
            manifestPlaceholders["appName"] = "Haydn Test"
        }
        // -Phaydn.shrinkDebug=true: shrunk like a release, but it can still reach a server on this computer.
        if (providers.gradleProperty("haydn.shrinkDebug").getOrElse("false").toBoolean()) debug {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(*shrinkRules)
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
