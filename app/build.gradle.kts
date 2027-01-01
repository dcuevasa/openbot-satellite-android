plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing comes from the environment or ~/.gradle/gradle.properties, never from the repo.
fun signingValue(name: String): String? =
    (System.getenv(name) ?: providers.gradleProperty(name).orNull)?.takeIf { it.isNotBlank() }

val signingNames = listOf("ORBIT_KEYSTORE_PATH", "ORBIT_KEYSTORE_PASSWORD", "ORBIT_KEY_ALIAS", "ORBIT_KEY_PASSWORD")
val signing = signingNames.associateWith { signingValue(it) }
val hasReleaseKey = signing.values.all { it != null }
require(hasReleaseKey || signing.values.all { it == null }) {
    "Incomplete release signing: set all of ${signingNames.joinToString()} or none."
}

// -Porbit.abiSplits=true builds one APK per ABI instead of a single APK.
val abiSplits = providers.gradleProperty("orbit.abiSplits").orNull.toBoolean()
val supportedAbis = listOf("arm64-v8a", "armeabi-v7a")

android {
    namespace = "ai.openbot.satellite"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    // Needed to strip native libraries; without it they ship with debug info and build paths.
    ndkVersion = "27.1.12297006"

    defaultConfig {
        applicationId = "ai.openbot.satellite"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        if (!abiSplits) {
            ndk {
                abiFilters += supportedAbis
            }
        }
    }

    splits {
        abi {
            isEnable = abiSplits
            reset()
            include(*supportedAbis.toTypedArray())
        }
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(signing.getValue("ORBIT_KEYSTORE_PATH")!!)
                storePassword = signing.getValue("ORBIT_KEYSTORE_PASSWORD")
                keyAlias = signing.getValue("ORBIT_KEY_ALIAS")
                keyPassword = signing.getValue("ORBIT_KEY_PASSWORD")
            }
        }
    }

    androidResources {
        noCompress += listOf("tflite", "wav")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        // The release R8 configuration plus an on-device self-test (src/smoke). Never distributed.
        create("smoke") {
            initWith(getByName("release"))
            applicationIdSuffix = ".smoke"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation(project(":core:contracts"))
    implementation(project(":feature:ambient-ui"))
    implementation(project(":feature:kiosk"))
    implementation(project(":feature:voice-local"))
    implementation(project(":feature:protocol-ha"))
    implementation(project(":feature:protocol-openbot"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // QR pairing: on-device decoding only (no Google ML Kit).
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("androidx.camera:camera-view:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime:2.11.1")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    "smokeImplementation"("com.google.protobuf:protobuf-kotlin-lite:4.37.1")
}
