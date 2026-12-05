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
        versionCode = 8
        versionName = "0.3.1-a05"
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
    // A02：ARCore SDK（pin 1.51.0，AR Optional，非 ARCore 设备自动降级 CAMERA2_ONLY）
    implementation("com.google.ar:core:1.51.0")
    // C 端侧 2D 姿态运行时（Apache-2.0，pin 0.10.21 对齐 models/manifest.csv；权重 .task 外置校验）
    implementation("com.google.mediapipe:tasks-vision:0.10.21")
    testImplementation("junit:junit:4.13.2")
}
