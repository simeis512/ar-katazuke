plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.simeis512.arkatazuke"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.simeis512.arkatazuke"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    // CI とローカルで同じ署名にして、上書きインストールで設定（APIキー）が消えないようにする。
    // 開発用の鍵なので秘密ではない。
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        compose = true
    }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.arcore)
    implementation(libs.androidx.scenecore)
    implementation(libs.androidx.xr.compose)
    compileOnly(libs.androidx.extensions.xr)

    implementation(libs.material)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.concurrent.futures)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
}
