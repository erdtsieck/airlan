import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// The upload key lives outside the repository. Point AIRLAN_SIGNING at a properties file with
// storeFile, storePassword, keyAlias and keyPassword; without it, release builds are unsigned.
val signingProps = (System.getenv("AIRLAN_SIGNING") ?: "${System.getProperty("user.home")}/.airlan/signing.properties")
    .let(::File)
    .takeIf { it.isFile }
    ?.let { file -> Properties().apply { file.inputStream().use(::load) } }

android {
    namespace = "io.github.erdtsieck.airlan"
    // 37.2: Compose 1.13 compiles against it. targetSdk stays 37.
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "io.github.erdtsieck.airlan"
        minSdk = 26
        targetSdk = 37
        versionCode = 15
        versionName = "1.0.3"
    }

    signingConfigs {
        if (signingProps != null) {
            create("upload") {
                storeFile = File(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("upload")
        }
    }

    buildFeatures {
        compose = true
    }

    // The dependency metadata block is encrypted with a Google key. F-Droid cannot verify it
    // and requires it to be left out; Play does not need it either.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    testOptions {
        // MainViewModel's test constructs an Application and logs; android.jar only has stubs.
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            // The protocol tests share their vectors with the Node implementation.
            it.systemProperty("airlan.fixtures", rootProject.file("../test/fixtures").absolutePath)
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.kotlinx.coroutines.test)
}
