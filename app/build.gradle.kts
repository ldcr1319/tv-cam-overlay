plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tvcam.overlay"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.tvcam.overlay"
        minSdk = 24
        targetSdk = 34
        versionCode = 12
        versionName = "1.0.11"
    }

    signingConfigs {
        create("release") {
            // 固定签名证书，确保 GitHub Actions 每次构建的 APK 指纹一致，支持直接覆盖安装保留配置
            storeFile = file(System.getenv("SIGNING_STORE_FILE") ?: "tvcam-signing.jks")
            storePassword = System.getenv("SIGNING_STORE_PASSWORD") ?: "tvcam123456"
            keyAlias = System.getenv("SIGNING_KEY_ALIAS") ?: "tvcam"
            keyPassword = System.getenv("SIGNING_KEY_PASSWORD") ?: "tvcam123456"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = false
        }
    }

    packaging {
        jniLibs {
            // 必须开启，确保 libgo2rtc.so 被解压到 nativeLibraryDir 以供执行
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.videolan.android:libvlc-all:3.6.2")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
