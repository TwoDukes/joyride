plugins { id("com.android.application") }

android {
    namespace = "inc.fun.joyride"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    // F-Droid requires the APK signature block to omit Play dependency metadata.
    dependenciesInfo { includeInApk = false }
    defaultConfig {
        applicationId = "inc.fun.joyride"
        minSdk = 33
        targetSdk = 37
        versionCode = 36
        versionName = "0.1.18"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets.named("main") {
        java.directories.add("../kernel/service/src")
        kotlin.directories.add("../kernel/service/src")
        assets.directories.add("../kernel/runtime")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Release signing is managed outside the public project.
    buildTypes {
        release {
            applicationIdSuffix = ".diagpersonal"
            versionNameSuffix = "-diag5.5.7"
            isDebuggable = false
        }
        debug {
            applicationIdSuffix = ".diagpersonal.dev"
            versionNameSuffix = "-dev"
        }
    }
}

dependencies {
    implementation("androidx.activity:activity:1.13.0")
    implementation("androidx.browser:browser:1.10.0")
    implementation("io.github.dokar3:quickjs-kt-android:1.0.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
