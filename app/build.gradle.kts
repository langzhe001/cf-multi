plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "io.github.cfmulti.cf_multi"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.github.cfmulti.cf_multi" // same package: install-over Flutter v0.1.15
        minSdk = 23
        targetSdk = 36
        versionCode = 21 // > 16 (v0.1.15+16)
        versionName = "0.2.1"
    }
    buildTypes {
        release {
            // No signing keystore shipped; debug-signed until owner supplies
            // signing secrets. Do not publish as-is. R8 on for size.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
        debug { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}") }
}
kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }
dependencies {
    // Only runtime dependency: MULTI_PROFILE per-account WebView profiles.
    implementation("androidx.webkit:webkit:1.15.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
