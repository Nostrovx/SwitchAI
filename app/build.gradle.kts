plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.aboutLibraries)
}

android {
    namespace = "com.wstxda.switchai"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.wstxda.switchai"
        minSdk = 26
        targetSdk = 37
        versionCode = 439
        versionName = "4.2.0"
    }

    signingConfigs {
        getByName("debug") {
            val persistentKey = System.getenv("VOICEFIX_KEYSTORE_PATH")
            if (!persistentKey.isNullOrBlank()) {
                val password = requireNotNull(System.getenv("VOICEFIX_KEYSTORE_PASSWORD"))
                storeFile = file(persistentKey)
                storeType = "PKCS12"
                storePassword = password
                keyAlias = "voicefix"
                keyPassword = password
            }
        }
    }

    buildTypes {
        debug {
            // Install alongside the unmodified SwitchAI, preserving its settings.
            applicationIdSuffix = ".voicefix2"
            versionNameSuffix = "-voicefix-v2.4.15"
        }
        release {
            optimization {
                enable = true
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        jniLibs { pickFirsts += "**/libc++_shared.so" }
    }

    buildFeatures {
        viewBinding = true
        aidl = true
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    testImplementation(libs.junit)
    implementation(files("libs/sherpa-onnx-1.12.20.aar"))
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
    implementation(libs.kotlin.reflect)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.navigation)
    implementation(libs.androidx.transition)
    implementation(libs.androidx.splashscreen)
    implementation(libs.google.material)
    implementation(libs.aboutlibraries.view)
    implementation(libs.markdown.core)
    implementation(libs.markdown.linkify)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
}