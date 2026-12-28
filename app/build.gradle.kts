plugins {
    alias(libs.plugins.androidApplication)
}

android {
    namespace = "io.github.limuyang2.okcronet"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.limuyang2.okcronet"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        jvmToolchain(17)
    }
    buildFeatures {
        viewBinding = true
    }

    // Only the opt-in loopback suite needs HTTP on 127.0.0.1.
    if (providers.gradleProperty("uploadLoopbackTests").orNull == "true") {
        sourceSets.getByName("debug") {
            manifest.srcFile("src/uploadTest/AndroidManifest.xml")
            res.directories.add("src/uploadTest/res")
        }
        sourceSets.getByName("androidTest").kotlin.directories.add("src/uploadTest/kotlin")
    }
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)

    implementation(libs.squareup.okio)

    implementation(project(":okcronet"))

    implementation("org.chromium.net:cronet:500.1.0")
    implementation("org.chromium.net:cronet-bundled:500.1.0")
}
