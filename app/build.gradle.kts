plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.screentranslator.app"
    compileSdk = 35

    // Tự động tăng versionCode theo GITHUB_RUN_NUMBER mỗi khi push code mới lên GitHub
    val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
    val appVersionCode = if (ciRunNumber != null) 100 + ciRunNumber else 100
    val appVersionName = if (ciRunNumber != null) "1.1.$ciRunNumber" else "1.1.0"

    defaultConfig {
        applicationId = "com.screentranslator.app"
        minSdk = 26
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName

        buildConfigField("String", "GITHUB_OWNER", "\"thienhg223-bit\"")
        buildConfigField("String", "GITHUB_REPO", "\"screen-translator-android\"")

        vectorDrawables {
            useSupportLibrary = true
        }

        // Chỉ đóng gói thư viện native cho chip ARM điện thoại, giảm ~50% dung lượng APK
        // nhưng vẫn giữ nguyên 1 file đầu ra app/build/outputs/apk/debug/app-debug.apk cho GitHub Actions
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        getByName("debug") {
            // Dùng chung 1 khóa ký cố định giữa mọi máy ảo GitHub Actions để Android cho phép cài đè cập nhật (OTA)
            storeFile = file("ota-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // AndroidX Core, Lifecycle & DataStore
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.datastore.preferences)

    // Jetpack Compose (MainActivity UI)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // Kotlin Coroutines + Task.await() cho ML Kit
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)

    // Google ML Kit Text Recognition v2 (Đa ngôn ngữ: Latin, Chinese, Japanese, Korean)
    implementation(libs.mlkit.text.recognition.latin)
    implementation(libs.mlkit.text.recognition.chinese)
    implementation(libs.mlkit.text.recognition.japanese)
    implementation(libs.mlkit.text.recognition.korean)

    // Google ML Kit On-device Translation
    implementation(libs.mlkit.translate)
}
