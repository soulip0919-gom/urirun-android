import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ── 릴리스 서명 키 설정 (v1.0.16) ─────────────────────────────────────────────
// keystore.properties 는 프로젝트 루트 또는 release-signing/ 안에 두며 git 에 커밋하지 않습니다(.gitignore).
// 파일이 없으면 release 빌드는 서명 없이 진행되고 debug 빌드는 아무 영향이 없습니다.
val releaseKeystorePropsFile = listOf(
    rootProject.file("keystore.properties"),
    rootProject.file("release-signing/keystore.properties")
).firstOrNull { it.exists() }
val releaseKeystoreProps = Properties().apply {
    if (releaseKeystorePropsFile != null) {
        FileInputStream(releaseKeystorePropsFile).use { load(it) }
    }
}
val hasReleaseKeystore = releaseKeystorePropsFile != null &&
    !releaseKeystoreProps.getProperty("storeFile", "").isNullOrBlank() &&
    !releaseKeystoreProps.getProperty("storePassword", "").isNullOrBlank()

android {
    namespace = "com.urirun.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.urirun.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 17
        versionName = "1.0.16"
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = file(releaseKeystoreProps.getProperty("storeFile"))
                storePassword = releaseKeystoreProps.getProperty("storePassword")
                keyAlias = releaseKeystoreProps.getProperty("keyAlias")
                keyPassword = releaseKeystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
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
