plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "tv.reelbridge"
    compileSdk = 36
    buildFeatures { buildConfig = true }

    defaultConfig {
        applicationId = "tv.reelbridge"
        minSdk = 23
        targetSdk = 35
        versionCode = 4
        versionName = "1.3.0"
    }

    signingConfigs {
        if (System.getenv("RBT_STORE") != null) {
            create("localRelease") {
                storeFile = file(System.getenv("RBT_STORE"))
                storePassword = System.getenv("RBT_PASSWORD")
                keyAlias = "reelbridge"
                keyPassword = System.getenv("RBT_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("localRelease")
            ndk.abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "17" }
    packaging.resources.excludes += setOf(
        "META-INF/versions/**/OSGI-INF/**", "META-INF/DEPENDENCIES", "META-INF/INDEX.LIST"
    )
}

dependencies {
    implementation("org.videolan.android:libvlc-all:3.7.8") {
        // Use the standard library matched to our Kotlin compiler and D8.
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    }
    implementation("com.hierynomus:smbj:0.15.0")
    runtimeOnly("org.slf4j:slf4j-nop:2.0.18")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
