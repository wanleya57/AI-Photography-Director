plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.dafeiyu.photodirector"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.dafeiyu.photodirector"
        minSdk = 26
        targetSdk = 35
        versionCode = 7
        versionName = "0.3.1-a03"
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

    signingConfigs {
        getByName("debug") {
            // 项目内自带 debug keystore，避免依赖 C:\Users\<name>\.android 的写权限
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // A02：ARCore SDK（pin 1.51.0，PoC 通过前不追新）
    implementation("com.google.ar:core:1.51.0")
    testImplementation("junit:junit:4.13.2")
}
