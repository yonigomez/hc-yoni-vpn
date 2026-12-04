import java.io.File

plugins {
    id("com.android.application")
}

android {
    namespace = "com.hcyoni.vpn"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.hcyoni.vpn"
        minSdk = 26
        targetSdk = 36
        versionCode = 8
        versionName = "8.0.0"
    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("YONI_KEYSTORE_PATH") ?: "release.keystore"
            val ksPass = System.getenv("YONI_KEYSTORE_PASS") ?: ""
            val kAlias = System.getenv("YONI_KEY_ALIAS") ?: ""
            val kPass = System.getenv("YONI_KEY_PASS") ?: ""
            val ksFile = file(ksPath)
            if (ksFile.exists() && ksPass.isNotEmpty() && kAlias.isNotEmpty() && kPass.isNotEmpty()) {
                storeFile = ksFile
                storePassword = ksPass
                keyAlias = kAlias
                keyPassword = kPass
            }
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    buildTypes {
        release {
            val ksFile = file(System.getenv("YONI_KEYSTORE_PATH") ?: "release.keystore")
            val hasSecrets = ksFile.exists() && !System.getenv("YONI_KEYSTORE_PASS").isNullOrEmpty()
            if (hasSecrets) {
                signingConfig = signingConfigs.getByName("release")
            }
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

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/INDEX.LIST"
        }
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-service:2.10.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    implementation("com.github.mwiede:jsch:2.28.8")
}
