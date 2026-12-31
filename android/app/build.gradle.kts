plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android plugin.
    // Same plugin set as the proven sibling (dsh-go-android): no explicit
    // kotlin-android application; AGP 9 + Flutter plugin handle Kotlin.
    id("dev.flutter.flutter-gradle-plugin")
}

android {
    namespace = "io.github.cfmulti.cf_multi"
    compileSdk = flutter.compileSdkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        applicationId = "io.github.cfmulti.cf_multi"
        // Deviation from sibling (minSdk 26, forced by its rootfs exec):
        // 23 is this project's floor (Android Keystore AES-GCM); older
        // WebView without MULTI_PROFILE fails closed in-app.
        minSdk = 23
        // Deviation from sibling (targetSdk 28, forced by Termux exec):
        // no such need here, track Flutter's current target.
        targetSdk = flutter.targetSdkVersion
        versionCode = flutter.versionCode
        versionName = flutter.versionName
    }

    buildTypes {
        release {
            // No signing keystore is generated or shipped by this project.
            // Release builds are debug-signed until the owner supplies
            // signing secrets; see README.md. Do not publish as-is.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

dependencies {
    // Apache-2.0. Same version as sibling: MULTI_PROFILE per-account
    // WebView profiles (ProfileStore / WebViewCompat.setProfile).
    implementation("androidx.webkit:webkit:1.15.0")
    testImplementation("junit:junit:4.13.2")
}
