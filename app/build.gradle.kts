plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val store = providers.gradleProperty("store").getOrElse("community")
require(store in setOf("community", "play")) { "Unknown store: $store" }
val play = store == "play"
val provider = rootProject.file("premium/" + (if (play) "google-play" else "community") + "/src/main")
require(provider.resolve("java").isDirectory) { "Missing provider for $store" }
val packageId = if (play) "com.indieloper.miraclescroll" else "app.miraclescroll"
val isolated = providers.gradleProperty("isolated").orNull == "true"

android {
    sourceSets.getByName("main") {
        java.srcDir(provider.resolve("java"))
        res.srcDir(provider.resolve("res"))
    }
    if (play) {
        sourceSets.getByName("test").java.srcDir(provider.resolve("../test/java"))
        sourceSets.getByName("androidTest").java.setSrcDirs(listOf(provider.resolve("../androidTest/java")))
    }

    for (variant in listOf("debug", "release")) {
        sourceSets.getByName(variant).manifest.srcFile(provider.resolve("AndroidManifest.xml"))
    }
    namespace = "app.miraclescroll"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    defaultConfig {
        applicationId = packageId
        resValue("string", "shortcut_package", packageId)
        minSdk = 30
        targetSdk = 36
        resourceConfigurations += listOf("en")
        versionCode = 5
        versionName = "1.0.4"
        ndk { abiFilters += "arm64-v8a" }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Compress the install package for stores distributing the APK directly.
    packaging {
        dex.useLegacyPackaging = true
        jniLibs.useLegacyPackaging = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
            versionNameSuffix = "-debug"
            if (isolated) {
                applicationIdSuffix = ".portcheck"
                resValue("string", "shortcut_package", "$packageId.portcheck")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":core"))
    if (play) {
        implementation("com.android.billingclient:billing-ktx:8.3.0")
        implementation("androidx.work:work-runtime:2.11.2")
    }

    implementation(libs.androidx.core.ktx)
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation("com.google.android.material:material:1.12.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // ViewModel and LiveData
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.6.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.6.2")

    // Icons
    implementation("androidx.compose.material:material-icons-extended:1.5.4")

    // Coil for image loading
    implementation("io.coil-kt:coil-compose:2.5.0")

    // Open source editing libraries
    implementation("com.burhanrashid52:photoeditor:3.0.2")
    implementation("com.vanniktech:android-image-cropper:4.7.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.23.2")

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
