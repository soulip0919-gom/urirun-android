plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.urirun.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.urirun.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 12
        versionName = "1.0.11"
    }

    buildTypes {
        release {
            // 출시용 서명 설정은 PLAY_STORE_CHECKLIST.md 의 '서명 키 생성' 단계를 참고하세요.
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

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.webkit:webkit:1.12.1")

    // 삼성헬스(Health Connect) 연동
    // compileSdk 35 · AGP 8.7.3 과 호환되는 최신 1.1.0 계열 버전 (1.1.0-beta01: minCompileSdk=35, minAGP=8.6.0)
    // ※ 1.1.0 정식(2025-10)은 compileSdk 36 · AGP 8.9.1 이상을 요구합니다. compileSdk를 36으로 올릴 때 함께 바꿔도 됩니다.
    implementation("androidx.health.connect:connect-client:1.1.0-beta01")

    // HealthConnectManager 의 suspend 함수 실행용
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
