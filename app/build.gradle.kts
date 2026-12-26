plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.videocompressor"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.videocompressor"
        // minSdk 26 to support Media3 Transformer comfortably; targetSdk covers Android 14/15
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "1.4"
        // 日時復元などの実機テスト(DateRestorationTest)を connectedAndroidTest で実行する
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
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
    }
}

// Kotlin 2.x: jvmTarget is now configured via the compilerOptions DSL instead of
// the deprecated android.kotlinOptions { } block.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Core / UI
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    // 履歴一覧・一括圧縮キュー表示用
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // Jetpack Media3 - Transformer API for video compression / transcoding
    val media3Version = "1.4.1"
    implementation("androidx.media3:media3-transformer:$media3Version")
    implementation("androidx.media3:media3-common:$media3Version")
    implementation("androidx.media3:media3-effect:$media3Version")
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    // プレビュー再生用のUIコンポーネント (PlayerView) - VideoView(SurfaceView)を
    // ScrollView内に置くと発生する描画崩れを避けるためMedia3のPlayerViewを使用
    implementation("androidx.media3:media3-ui:$media3Version")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // 自動軽量化（フォルダ監視・夜間+充電中バックグラウンド実行）用
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    // 画像圧縮時のEXIF(撮影日時・GPS・向き)の読み書き
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
